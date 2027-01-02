#!/usr/bin/env python3
# state:svc.data=current,missing-field
"""Regression corpus for voice-check.py verdicts, replayed against real
captured sessions on the checker host (needs its venv and sessions dir).

Cases:
- mic-1798475873099: short non-speech burst; slice and whole both decode
  empty, nothing inserted. Must be clean (empty stretches lost nothing).
- mic-1798475884549: ordinary clean dictation. Must stay clean.
- mic-1798475856285: inserted text differs from whole by 18 words. Must
  stay anomaly.
- mic-1798476239530: 133 s dictation; whole reference comes from 60 s
  windows (a single decode truncates). Fragment-level instability in
  both directions, quiet tail. Must stay anomaly under the diff rule,
  with the windowed note attached.
- mic-1798476410452: inserted carries a tail sentence the host whole
  decode never heard (its dead zone). Extras are not loss: must be clean.
- mic-1798478087258: inserted-vs-whole diff was extra words only
  (directed missing = 0). Must be clean.
- mic-1798570259692: whole heard "three D", inserted has "3D", same
  words in different formats. Must be clean after number folding.
- mic-1798602242427: the phone recognised "not" in a stretch but its
  overlap dedupe dropped it from the field. Must stay anomaly (logged
  inserted still lacks the word; the app fix is verified separately).
- mic-1798642692475: whole decode stutters "I want" twice where the
  field has it once, plus a garble variant; final slice is silent tail.
  Must stay anomaly at directed missing 3, with no blank-stretch flag.
- mic-1798658583346: the 3 differing words are hesitation fillers the
  whole decode heard and slices did not. Must be clean.
- mic-1798658642628: whole-vs-slice ASR variants (discuss/discussed,
  on/one) reproduced identically by host slices; directed missing 2.
  Must stay anomaly at the threshold (borderline decode variance).
- mic-1798666498819: whole heard "want to", inserted has "wanna".
  Must be clean after contraction expansion.
- mic-1798668264309: 1.2 s room tone, no speech slices, nothing
  recognised or inserted. Must read clean, not unverifiable.
- mic-1798677661516: third slice recognised words before the overlap
  anchor that dedupe discarded (15 words lost from the field). Must
  stay anomaly on the logged inserted text; the app fix is verified
  separately.
- mic-1798822487993: whole heard "200"/"100", inserted has "two
  hundred"/"one hundred". Must be clean after number-phrase folding.
- mic-1798850471464: final slice recognised empty on phone and host;
  whole decode hears the tail words. Must stay anomaly on the logged
  inserted text (backstop race fixed in app, verified separately).
- mic-1798850582373: middle slice recognised empty on phone and host;
  extending it by a second hears its words. Must stay anomaly on the
  logged inserted text (extended-context slice retry fixed in app).
- mic-1798851898411: whole heard "other"/"bullshit" where slices heard
  "auto"/"bull should"; directed missing 2 but recognised == inserted
  apart from overlap repeats, nothing dropped. Must stay anomaly at
  the threshold (borderline decode variance).
- mic-1798852101323: phone slice 3 missed "to your render." and slice 4
  heard them before the overlap anchor; kept per dcdc740 but landed
  after the already-inserted anchor text, so the words are in the field
  out of order. Directed missing 2, nothing dropped. Must stay anomaly
  at the threshold.
- mic-1798852193822: whole heard "figure this out"/"What the what" where
  phone and host slices heard "figure that out"/"What the but"; directed
  missing 2 but recognised == inserted apart from overlap repeats,
  nothing dropped. Must stay anomaly at the threshold (borderline
  decode variance).
Exits 0 with a skip note where the venv or corpus is unavailable.
"""
import os
import subprocess
import sys

here = os.path.dirname(os.path.realpath(__file__))
analysis = os.environ.get("VOICE_ANALYSIS_DIR", os.path.expanduser("~/voice-analysis"))
python = os.environ.get("VOICE_CHECK_PYTHON", os.path.join(analysis, ".venv/bin/python"))
sessions = os.path.join(analysis, "sessions")

CASES = {
    "mic-1798475873099": "clean",
    "mic-1798475884549": "clean",
    "mic-1798475856285": "anomaly",
    "mic-1798476239530": "anomaly",
    "mic-1798476410452": "clean",
    "mic-1798478087258": "clean",
    "mic-1798570259692": "clean",
    "mic-1798602242427": "anomaly",
    "mic-1798642692475": "anomaly",
    "mic-1798658583346": "clean",
    "mic-1798658642628": "anomaly",
    "mic-1798666498819": "clean",
    "mic-1798668264309": "clean",
    "mic-1798677661516": "anomaly",
    "mic-1798822487993": "clean",
    "mic-1798850471464": "anomaly",
    "mic-1798850582373": "anomaly",
    "mic-1798851898411": "anomaly",
    "mic-1798852101323": "anomaly",
    "mic-1798852193822": "anomaly",
}

if not (os.path.exists(python) and os.path.isdir(sessions)):
    print("skip: checker venv or sessions corpus not available here")
    sys.exit(0)

failed = 0
for base, want in CASES.items():
    if not os.path.exists(os.path.join(sessions, base + ".pcm")):
        print("skip: %s not in corpus" % base)
        continue
    out = subprocess.run(
        [python, os.path.join(here, "voice-check.py"), "sessions/%s.pcm" % base],
        cwd=analysis, capture_output=True, text=True, timeout=600,
    ).stdout
    got = None
    for line in out.splitlines():
        if line.startswith("%s.pcm: " % base):
            got = line.split(": ", 1)[1].strip()
    if got == want:
        print("ok: %s -> %s" % (base, got))
    else:
        print("FAIL: %s -> %r, want %s\n%s" % (base, got, want, out))
        failed += 1

sys.exit(1 if failed else 0)
