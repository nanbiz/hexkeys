#!/usr/bin/env bash
# The timer retries captured sessions offline. A verdict stays in the
# outbox until the incident update and owner notification both succeed.
set -euo pipefail
umask 077
here=$(dirname "$(realpath "$0")")
STATE="${VOICE_MONITOR_STATE:-$HOME/.local/state/hexkeys-voice-monitor}"
[ ! -f "$STATE/monitor.env" ] || . "$STATE/monitor.env"
HOST="${VOICE_MONITOR_HOST:-}"
REMOTE_DIR="${VOICE_MONITOR_REMOTE:-$HOME/voice-analysis}"
mkdir -p "$STATE"/{sessions,outbox}
cd "$STATE"
exec 9>monitor.lock
flock -n 9 || exit 0
touch checked.txt

# route-item works to a 40 s budget of its own and retries a timed-out
# send for minutes on a busy T3; the old 25 s wrapper killed it mid-retry
# (2027-01-02: every tick failed at the same outbox item). Give it 90 s
# and, for verdicts, a stable --id so a retry dedups by read-back instead
# of sending the same anomaly twice.
notify() {
    local msg="$1. voice-monitor, owner \"Phone dictation failures\"" id=${2:-}
    if [[ -n ${VOICE_MONITOR_THREAD:-} ]]; then
        timeout 90 t3 thread send "$VOICE_MONITOR_THREAD" "$msg" >>monitor.log 2>&1
    elif [[ -n $id ]]; then
        timeout 90 route-item --id "$id" "$msg" >>monitor.log 2>&1
    else
        timeout 90 route-item "$msg" >>monitor.log 2>&1
    fi
}

fail() {
    echo "$(date -Is) $1" >>monitor.log
    if [[ $(cat last-error 2>/dev/null || :) != "$1" ]]; then
        notify "HexKeys $1, see monitor.log" && echo "$1" >last-error
    fi
    exit 1
}

# Expected transient states (the phone is simply away): notify once via
# the same last-error dedup, but exit 0 so the timer unit does not read
# as a service failure every offline run.
softfail() {
    echo "$(date -Is) $1" >>monitor.log
    if [[ $(cat last-error 2>/dev/null || :) != "$1" ]]; then
        notify "HexKeys $1, see monitor.log" && echo "$1" >last-error
    fi
}

deliver() {
    local base=$1 verdict
    verdict=$(cat "outbox/$base")
    if ! grep -Fxq "$base" checked.txt; then
        if [[ $verdict == anomaly && -n ${VOICE_MONITOR_BUG_ID:-} ]]; then
            python3 - "$STATE" "$base" "$VOICE_MONITOR_BUG_ID" "${VOICE_MONITOR_BUG_START:-}" <<'PY'
import json, os, sys
state, names, bug_id, bug_start = sys.argv[1:5]
update = {
    "id": bug_id,
    "title": "hexkeys dictation still drops words after a7b55ed fix",
    "start": bug_start,
    "foundBy": "live",
    "project": "nanbiz/hexkeys",
    "symptom": "User reports dictation on the physical phone still drops words at the beginning, middle and end after commit a7b55ed (v1.2.4) and the debug capture build; emulator synthetic dictate tests had passed, so the real microphone path remains unverified.",
    "cause": "proven from captured recordings: independent offline stretches lose decoder context, and roughly one slice in four or five decodes empty (decoder dead zones). Fixes landed in the overlap, retry and whole-session backstop commits, pending user verdict on device.",
    "open": "automatic monitor flagged sessions %s; details in %s/anomalies.log" % (names, state),
}
with open(os.path.join(state, "bug-update.json"), "w") as f:
    json.dump(update, f)
PY
            timeout 20 bug-report "$STATE/bug-update.json" >>monitor.log 2>&1 || {
                echo "$(date -Is) delivery pending for $base: incident update failed" >>monitor.log
                return 1
            }
        fi
        if [[ $verdict != clean ]]; then
            # A busy T3 is transient: the verdict stays in the outbox for
            # the next tick, but this run must go on collecting and
            # checking (2027-01-02: exit 1 here blocked every later tick
            # at the same undelivered item).
            if ! notify "HexKeys dictation $verdict $base, see anomalies.log" "vm-$base"; then
                echo "$(date -Is) delivery pending for $base: notification failed, stays in outbox" >>monitor.log
                return 1
            fi
        fi
        echo "$base" >>checked.txt
    fi
    rm "outbox/$base"
}

shopt -s nullglob
for pending in outbox/mic-*; do deliver "${pending##*/}" || true; done
if [[ ${1:-} == --deliver-only ]]; then exit 0; fi
problem=""
if serial=$(timeout 30 adb-phone 2>>monitor.log) && [[ -n $serial ]]; then
    phone=(adb -s "$serial")
    listing=$(timeout 20 "${phone[@]}" shell run-as io.github.tieo.hexkeys ls files/voice-dump/ 2>>monitor.log) || fail "capture listing failed"
    for name in $listing; do
        name=${name%$'\r'}
        [[ $name =~ ^mic-[0-9]+[.]pcm$ ]] || continue
        base=${name%.pcm}
        if grep -Fxq "$base" checked.txt || [[ -f sessions/$name && -f sessions/$base.log ]]; then
            # Already captured here (verified complete at capture time):
            # the phone's pair can go, so uncollected captures are the
            # only ones the keyboard's storage cap ever has to drop.
            if [[ -s sessions/$name ]]; then
                timeout 20 "${phone[@]}" shell run-as io.github.tieo.hexkeys rm "files/voice-dump/$name" "files/voice-dump/$base.log" >>monitor.log 2>&1 || true
            fi
            continue
        fi
        for ext in log pcm; do
            timeout 45 "${phone[@]}" exec-out run-as io.github.tieo.hexkeys cat "files/voice-dump/$base.$ext" >"$ext.part" 2>>monitor.log || { problem="capture transfer failed"; continue 2; }
        done
        # A recording in progress has no final slice yet.
        samples=$(sed -nE 's/^at=[0-9]+ samples=([0-9]+) final .*/\1/p' log.part)
        if [[ -z $samples ]]; then
            # Revisit unfinished captures on the next timer tick.
            if [[ $(( $(date +%s) - ${base#mic-} / 1000 )) -gt 3600 ]]; then
                problem="capture missing final slice"
            fi
            continue
        fi
        [[ $samples =~ ^[0-9]+$ ]] || { problem="invalid sample count"; continue; }
        [[ -s pcm.part && $(stat -c%s pcm.part) == $((2 * samples)) ]] || { problem="incomplete audio"; continue; }
        mv log.part "sessions/$base.log"
        mv pcm.part "sessions/$name"
        # Verified complete copy in hand: the phone's pair is collected,
        # so delete it there instead of letting the keyboard's cap drop
        # captures nobody has pulled yet.
        timeout 20 "${phone[@]}" shell run-as io.github.tieo.hexkeys rm "files/voice-dump/$name" "files/voice-dump/$base.log" >>monitor.log 2>&1 || true
    done
else
    problem="phone unavailable"
fi

for path in sessions/mic-*.pcm; do
    base=${path##*/}
    base=${base%.pcm}
    [[ $base =~ ^mic-[0-9]+$ ]] || continue
    grep -Fxq "$base" checked.txt && continue
    [[ -s $path && -s sessions/$base.log ]] || { problem="incomplete capture"; continue; }
    [[ -n $HOST && $REMOTE_DIR =~ ^/[a-zA-Z0-9_./-]+$ ]] || fail "checker configuration invalid"
    timeout 60 scp -q -o BatchMode=yes "$here/voice-check.py" "$HOST:$REMOTE_DIR/" || fail "checker upload failed"
    timeout 90 rsync -aq "$path" "sessions/$base.log" "$HOST:$REMOTE_DIR/sessions/" || fail "audio upload failed"
    status=0
    timeout 3300 ssh -o BatchMode=yes "$HOST" "cd $REMOTE_DIR && T3CODE_THREAD_ID=hexkeys-voice-monitor remote-run --cpu 4 --mem 4 --max-time 60 --label voice-check -- .venv/bin/python voice-check.py $path --json-out monitor-$base.json" >result.part 2>&1 || status=$?
    if [[ $(grep -F -c "$base.pcm: " result.part) != 1 ]]; then
        # The queued run landed somewhere without the checker venv (or
        # never ran): decode directly on the checker host instead of
        # leaving this session unchecked forever.
        status=0
        timeout 600 ssh -o BatchMode=yes "$HOST" "cd $REMOTE_DIR && .venv/bin/python voice-check.py $path --json-out monitor-$base.json" >result.part 2>&1 || status=$?
    fi
    cat result.part >>monitor.log
    case $status in
        0) verdict=clean;;
        1) verdict=unverifiable;;
        2) verdict=anomaly;;
        *) problem="checker failed"; continue;;
    esac
    # SSH and the queue can return the checker's exit codes themselves.
    [[ $(grep -F -c "$base.pcm: " result.part) == 1 ]] &&
        grep -Fxq "$base.pcm: $verdict" result.part || { problem="checker returned no matching verdict"; continue; }
    if [[ $verdict != clean ]]; then
        echo "=== $(date -Is) $base" >>anomalies.log
        cat result.part >>anomalies.log
    fi
    echo "$verdict" >verdict.part
    mv verdict.part "outbox/$base"
    deliver "$base" || true
done
if [[ -n $problem ]]; then
    if [[ $problem == "phone unavailable" ]]; then
        softfail "$problem"
        exit 0
    fi
    fail "$problem"
fi
rm -f last-error
