#!/usr/bin/env bash
# Regular check-up for captured dictations: pull new sessions from the
# phone, transcribe them whole on the checker host, and diff against
# what the keyboard produced. Clean sessions are filed away silently;
# anomalies land in the state directory's anomalies.log and update the
# bug report. Run by cron every 30 minutes; safe to run by hand any
# time. Local values (checker host, bug report id) come from the
# environment or $STATE/monitor.env, never from this file.
set -uo pipefail
STATE="${VOICE_MONITOR_STATE:-$HOME/.local/state/hexkeys-voice-monitor}"
[ -f "$STATE/monitor.env" ] && . "$STATE/monitor.env"
HOST="${VOICE_MONITOR_HOST:-}"
REMOTE_DIR="${VOICE_MONITOR_REMOTE:-$HOME/voice-analysis}"
mkdir -p "$STATE/sessions"
cd "$STATE" || exit 1

serial=$(adb-phone 2>/dev/null) || exit 0
[ -n "$serial" ] || exit 0

listing=$(adb -s "$serial" shell run-as io.github.tieo.hexkeys ls files/voice-dump/ 2>/dev/null) || exit 0
new=()
for name in $listing; do
    case "$name" in mic-*.pcm) ;; *) continue;; esac
    base=${name%.pcm}
    if [ -e "sessions/$base.pcm" ] || grep -qx "$base" checked.txt 2>/dev/null; then
        continue
    fi
    if adb -s "$serial" exec-out run-as io.github.tieo.hexkeys cat files/voice-dump/$name > "sessions/$name" 2>/dev/null \
        && adb -s "$serial" exec-out run-as io.github.tieo.hexkeys cat files/voice-dump/$base.log > "sessions/$base.log" 2>/dev/null \
        && [ -s "sessions/$name" ]; then
        echo "$base" >> checked.txt
        new+=("$base")
    fi
done
[ ${#new[@]} -eq 0 ] && exit 0
[ -n "$HOST" ] || { echo "voice-monitor: VOICE_MONITOR_HOST unset" >> "$STATE/monitor.log"; exit 1; }

scp -q "$(dirname "$0")/voice-check.py" "$HOST:$REMOTE_DIR/" || exit 1
rsync -aq sessions/ "$HOST:$REMOTE_DIR/sessions/" || exit 1
bases=$(printf "sessions/%s.pcm " "${new[@]}")
# The checker decodes with 4 threads and peaks near 3 GiB; ask the
# checker host's queue for exactly that, so hub governance sees it.
out=$(ssh -o BatchMode=yes "$HOST" "cd $REMOTE_DIR && T3CODE_THREAD_ID=hexkeys-voice-monitor remote-run --cpu 4 --mem 4 --max-time 60 --label voice-check -- .venv/bin/python voice-check.py $bases --json-out monitor-${new[0]}.json" 2>&1)
status=$?
echo "$out" >> "$STATE/monitor.log"
if [ "$status" -eq 2 ]; then
    {
        echo "=== $(date -Is) anomaly in: ${new[*]}"
        echo "$out"
    } >> "$STATE/anomalies.log"
    if [ -n "${VOICE_MONITOR_BUG_ID:-}" ]; then
        python3 - "$STATE" "${new[*]}" "$VOICE_MONITOR_BUG_ID" "${VOICE_MONITOR_BUG_START:-}" <<'PY'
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
        bug-report "$STATE/bug-update.json" >> "$STATE/monitor.log" 2>&1 || true
    fi
fi
exit 0
