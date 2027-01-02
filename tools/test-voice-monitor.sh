#!/usr/bin/env bash
set -eu
monitor=$(realpath "$(dirname "$0")/voice-monitor.sh")
export VOICE_MONITOR_STATE
VOICE_MONITOR_STATE=$(mktemp -d)
trap 'rm -rf "$VOICE_MONITOR_STATE"' EXIT
cd "$VOICE_MONITOR_STATE"
export PATH="$PWD:$PATH" VOICE_MONITOR_HOST=fake VOICE_MONITOR_THREAD=owner
cat > fake <<'SH'
#!/usr/bin/env bash
case ${0##*/} in
 adb-phone) echo mock;;
 adb) case $* in
 *' ls '*) echo mic-123.pcm;;
 *.pcm) printf 'xx';;
 *) echo 'at=1 samples=1 final absStart=0 absEnd=1 speech=true'; echo 'recognised: test';;
 esac;;
 ssh) echo run >> calls; cat result; exit "$(cat status)";;
 t3) [ ! -e reject ] || exit 1; echo "$*" >> sent;;
esac
SH
chmod +x fake
for name in adb-phone adb ssh scp rsync t3; do cp fake "$name"; done
run() { bash "$monitor"; }
echo 2 > status
echo 'invalid argument' > result
if run; then echo 'checker failure swallowed'; exit 1; fi
! grep -qs mic-123 checked.txt || exit 1
run && exit 1
test "$(wc -l < sent)" = 1
echo 'mic-123.pcm: anomaly' > result
touch reject
run || exit 1
test -f outbox/mic-123
! grep -qs mic-123 checked.txt || exit 1
rm reject
run
run
test "$(wc -l < calls)" = 5
test "$(wc -l < sent)" = 2
grep -q 'mic-123' sent
grep -qx mic-123 checked.txt
: > checked.txt
echo 'mic-123.pcm: clean' > result
echo 0 > status
run
test "$(wc -l < sent)" = 2
grep -qx mic-123 checked.txt
: > checked.txt
touch sessions/mic-100.pcm
run && exit 1
grep -qx mic-123 checked.txt
test "$(wc -l < sent)" = 3
grep -q 'incomplete capture' sent
