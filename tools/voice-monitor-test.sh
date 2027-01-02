#!/usr/bin/env bash
# state:svc.capacity=under-cap,over-cap
# Stubbed test for voice-monitor.sh collection retention: the monitor must
# never delete a capture from the phone until a verified complete copy is
# in sessions/, an interrupted transfer must leave no partial pair under
# the real name (so the next run retries), and captures from many offline
# dictations must survive until collected.
set -uo pipefail

here=$(dirname "$(realpath "$0")")
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
mkdir -p "$TMP/bin" "$TMP/phone" "$TMP/state"
export STUB_STATE="$TMP/stubstate"
mkdir -p "$STUB_STATE"

cat >"$TMP/bin/adb-phone" <<'EOF'
#!/usr/bin/env bash
[ -f "$STUB_STATE/phone-up" ] && echo "fakephone:5555"
EOF
cat >"$TMP/bin/adb" <<'EOF'
#!/usr/bin/env bash
# adb -s SERIAL <shell|exec-out> run-as io.github.tieo.hexkeys <cmd...>
phone_dir="$STUB_STATE/phone"
[ -d "$phone_dir" ] || exit 1
mode=$3; shift 5
case "$mode" in
  shell)
    case "$*" in
      "ls files/voice-dump/") ls "$phone_dir" ;;
      rm\ *) for f in ${*:2}; do rm -f "$phone_dir/${f##*/}"; done ;;
      *) echo "stub adb shell: $*" >&2; exit 1 ;;
    esac ;;
  exec-out)
    file=$2
    base=$(basename "$file")
    if [ -f "$STUB_STATE/interrupt-$base" ]; then
        rm -f "$STUB_STATE/interrupt-$base"
        head -c 10 "$phone_dir/$base"
        exit 1
    fi
    cat "$phone_dir/$base" ;;
  *) echo "stub adb mode: $mode" >&2; exit 1 ;;
esac
EOF
for tool in scp rsync t3; do
    printf '#!/usr/bin/env bash\nexit 0\n' >"$TMP/bin/$tool"
done
cat >"$TMP/bin/route-item" <<'EOF'
#!/usr/bin/env bash
echo "$*" >>"$STUB_STATE/route-calls"
if [ -f "$STUB_STATE/fail-route" ] && grep -q "$(cat "$STUB_STATE/fail-route")" <<<"$*"; then
    exit 1
fi
exit 0
EOF
cat >"$TMP/bin/ssh" <<'EOF'
#!/usr/bin/env bash
base=$(printf '%s' "$*" | grep -oE 'mic-[0-9]+' | head -1)
echo "$base.pcm: clean"
EOF
chmod +x "$TMP/bin/"*
ln -s "$TMP/phone" "$STUB_STATE/phone"

make_session() {
    local stamp=$1 samples=$2
    python3 -c "import sys; sys.stdout.buffer.write(b'\\x01\\x00' * $samples)" >"$TMP/phone/mic-$stamp.pcm"
    printf 'session startedAt=1 wall=2\nat=1 samples=%s final absStart=0 absEnd=%s count=%s peak=0.1 min=0 speech=true\nrecognised: hello\ninserted: hello\n' \
        "$samples" "$samples" "$samples" >"$TMP/phone/mic-$stamp.log"
}

run_monitor() {
    PATH="$TMP/bin:$PATH" VOICE_MONITOR_STATE="$TMP/state" VOICE_MONITOR_HOST=fakehost \
    VOICE_MONITOR_REMOTE="$TMP/remote" timeout 120 bash "$here/voice-monitor.sh" "$@" >"$TMP/run.log" 2>&1
}

failures=0
check() {
    if eval "$2"; then echo "ok: $1"; else echo "FAIL: $1"; failures=$((failures + 1)); fi
}

# A: more than ten dictations while the phone stays unreachable.
for i in $(seq 1001 1015); do make_session "$i" 800; done
run_monitor; run_monitor; run_monitor; rc=$?
check "offline: exit 0 so the timer unit is not a failure" "[[ $rc == 0 ]]"
check "offline: all 15 phone pairs survive" \
    '[[ $(ls "$TMP/phone" | grep -c "\.pcm$") == 15 ]]'
check "offline: nothing collected" \
    '[[ -z $(ls "$TMP/state/sessions" 2>/dev/null) ]]'

# B: an interrupted transfer leaves no partial pair and retried next run.
touch "$STUB_STATE/phone-up" "$STUB_STATE/interrupt-mic-1002.pcm"
run_monitor
check "interrupted: phone pair intact" \
    '[[ -f "$TMP/phone/mic-1002.pcm" && -f "$TMP/phone/mic-1002.log" ]]'
check "interrupted: no partial pair under the real name" \
    '[[ ! -e "$TMP/state/sessions/mic-1002.pcm" ]]'
check "interrupted: not marked checked" \
    '! grep -Fxq mic-1002 "$TMP/state/checked.txt"'
check "..but the other fourteen collected and phone copies deleted" \
    '[[ $(ls "$TMP/phone" | grep -c "\.pcm$") == 1 && -s "$TMP/state/sessions/mic-1001.pcm" ]]'
run_monitor
check "retry: interrupted session now collected, phone pair deleted" \
    '[[ ! -e "$TMP/phone/mic-1002.pcm" && -s "$TMP/state/sessions/mic-1002.pcm" ]]'

# C: a recording still in progress (no final slice) is left alone.
make_session 1016 800
printf 'session startedAt=1 wall=2\nat=1 samples=800 read n=800\n' >"$TMP/phone/mic-1016.log"
run_monitor
check "in-progress: left on the phone, not captured" \
    '[[ -f "$TMP/phone/mic-1016.pcm" && ! -e "$TMP/state/sessions/mic-1016.pcm" ]]'

# D: sweep. A pair left on the phone by an older monitor (already
# captured and checked here) is deleted without re-collecting.
make_session 1003 800
run_monitor
check "sweep: already-collected phone pair deleted" \
    '[[ ! -e "$TMP/phone/mic-1003.pcm" ]]'

# E: a failed delivery stays pending without blocking the run or the
# items behind it, and retries under the same route-item id.
echo anomaly >"$TMP/state/outbox/mic-2001"
echo unverifiable >"$TMP/state/outbox/mic-2002"
echo mic-2001 >"$STUB_STATE/fail-route"
run_monitor --deliver-only; rc=$?
check "delivery-failure: exit 0, not a service failure" "[[ $rc == 0 ]]"
check "delivery-failure: failed verdict stays in the outbox" \
    '[[ -f "$TMP/state/outbox/mic-2001" && ! -f "$TMP/state/outbox/mic-2002" ]]'
check "delivery-failure: later verdict still delivered and checked" \
    'grep -Fxq mic-2002 "$TMP/state/checked.txt" && ! grep -Fxq mic-2001 "$TMP/state/checked.txt"'
check "delivery-failure: stable route-item id used" \
    'grep -q -- "--id vm-mic-2001" "$STUB_STATE/route-calls"'
rm -f "$STUB_STATE/fail-route"
run_monitor --deliver-only
check "delivery-retry: pending verdict delivered under the same id" \
    '[[ ! -e "$TMP/state/outbox/mic-2001" ]] && grep -Fxq mic-2001 "$TMP/state/checked.txt" && [[ $(grep -c -- "--id vm-mic-2001" "$STUB_STATE/route-calls") == 2 ]]'

if [ "$failures" -gt 0 ]; then
    echo "$failures check(s) failed; last run log:"
    tail -20 "$TMP/run.log"
    exit 1
fi
echo "voice-monitor retention checks passed"
