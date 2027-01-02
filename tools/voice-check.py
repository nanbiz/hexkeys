#!/usr/bin/env python3
"""Check one captured dictation against itself.

A debug session is a mic-<stamp>.pcm (the raw microphone stream) beside
mic-<stamp>.log (read timings, stretch boundaries, recognised text).
This decodes the recording whole and slice by slice with the same model
and diffs them: slices that decode empty, or whose text the whole
reading contradicts, are where words were lost, duplicated, or invented
by the chunking rather than misheard in the audio.

Usage: voice-check.py [--model-dir DIR] [--json-out FILE] SESSION...
Each SESSION is a .pcm path, its .log beside it (or a directory of
mic-*.pcm). Exit 0 when every session checks clean, 2 on anomaly,
1 when a session cannot be checked (e.g. no recognised text recorded).
"""
import argparse
import json
import math
import os
import re
import struct
import sys

PAD = 4800


NUMBER_WORDS = {
    "zero": "0", "one": "1", "two": "2", "three": "3", "four": "4",
    "five": "5", "six": "6", "seven": "7", "eight": "8", "nine": "9",
    "ten": "10", "eleven": "11", "twelve": "12", "thirteen": "13",
    "fourteen": "14", "fifteen": "15", "sixteen": "16", "seventeen": "17",
    "eighteen": "18", "nineteen": "19", "twenty": "20", "thirty": "30",
    "forty": "40", "fifty": "50", "sixty": "60", "seventy": "70",
    "eighty": "80", "ninety": "90",
}


FILLERS = {"um", "uh", "uhm", "umm", "uhh", "hmm"}

CONTRACTIONS = {"wanna": ["want", "to"], "gonna": ["going", "to"], "gotta": ["got", "to"]}


NUMBER_VALUES = {w: int(v) for w, v in NUMBER_WORDS.items()}


def _number_phrase(parts, i):
    """(value, next index) for a number phrase at parts[i], else None.

    Handles digit tokens and word quantities ("two hundred" -> 200,
    "fifty nine" -> 59), stopping at the first non-number part.
    """
    total = 0
    current = 0
    j = i
    seen = False
    while j < len(parts):
        part = parts[j]
        if part.isdigit():
            current += int(part)
        elif part in NUMBER_VALUES:
            current += NUMBER_VALUES[part]
        elif part == "hundred":
            current = (current or 1) * 100
        elif part in ("thousand", "million"):
            total += (current or 1) * (1000 if part == "thousand" else 1000000)
            current = 0
        else:
            break
        seen = True
        j += 1
    if not seen:
        return None
    return str(total + current), j


def words(text):
    # Split letter/digit boundaries ("3d" -> "3", "d"), fold number
    # phrases to their value ("two hundred" -> "200") and expand
    # contractions ("wanna" -> "want", "to"), so the same words heard
    # in different formats do not count as missing. Hesitation fillers
    # are dropped: whole and slice decodes hear them inconsistently,
    # and they carry no content whose loss would matter.
    parts = []
    for token in re.findall(r"[a-z0-9']+", text.lower()):
        for part in re.findall(r"[a-z']+|[0-9]+", token):
            if part in CONTRACTIONS:
                parts.extend(CONTRACTIONS[part])
            elif part not in FILLERS:
                parts.append(part)
    out = []
    i = 0
    while i < len(parts):
        parsed = _number_phrase(parts, i)
        if parsed is None:
            out.append(parts[i])
            i += 1
        else:
            value, i = parsed
            out.append(value)
    return out


def missing_words(reference, text):
    """Words in [reference] not matched in order in [text] (LCS-based).

    Loss only runs one way: words the whole decode hears that never
    reached the field. Extra words in the text (re-heard fragments,
    a tail the whole decode's dead zone missed) are not loss.
    """
    R, T = words(reference), words(text)
    if not R:
        return 0
    dp = [0] * (len(T) + 1)
    for r in R:
        prev = 0
        for j, t in enumerate(T, 1):
            cur = dp[j]
            dp[j] = prev + 1 if r == t else max(dp[j], dp[j - 1])
            prev = cur
    return len(R) - dp[len(T)]


def word_diff(a, b):
    A, B = words(a), words(b)
    dp = list(range(len(B) + 1))
    for i in range(1, len(A) + 1):
        prev, dp[0] = dp[0], i
        for j in range(1, len(B) + 1):
            cur = dp[j]
            dp[j] = min(dp[j] + 1, dp[j - 1] + 1, prev + (A[i - 1] != B[j - 1]))
            prev = cur
    return dp[len(B)]


def strip_overlap(previous, nxt):
    """next without the words it shares with the end of previous (fuzzy, as in the app)."""
    def cleaned(w):
        return re.sub(r"^[^a-z0-9']+|[^a-z0-9']+$", "", w.lower())
    P = [cleaned(w) for w in previous.split() if cleaned(w)]
    N = [cleaned(w) for w in nxt.split() if cleaned(w)]
    orig = nxt.split()
    for k in range(min(len(P), len(N)), 1, -1):
        for trim in range(0, 4):
            end = len(P) - trim
            if end - k < 0:
                continue
            suf = P[end - k:end]
            for j in range(0, 7):
                if j + k > len(N):
                    continue
                seg = N[j:j + k]
                m = sum(1 for a, b in zip(suf, seg) if a == b)
                if m >= max(2, -(-7 * k // 10)) and (suf[0] == seg[0] or m == k):
                    # Keep unmatched words after the last matched one:
                    # new speech inside the window, not overlap. Words
                    # before the segment are kept too unless they are
                    # exactly the previous text's run-up to the anchor
                    # (already handed on); otherwise this stretch heard
                    # them first and discarding loses recognised words.
                    last = max((i for i in range(k) if suf[i] == seg[i]), default=k - 1)
                    anchor = end - k
                    already = j <= anchor and P[anchor - j:anchor] == N[:j]
                    kept = ([] if already else orig[:j]) + orig[j + last + 1:]
                    return " ".join(kept)
    return nxt


def overlap_merge(previous, nxt):
    """Previous with nxt's kept words spliced in at speech order (the app's merged text)."""
    def cleaned(w):
        return re.sub(r"^[^a-z0-9']+|[^a-z0-9']+$", "", w.lower())
    praw = [w for w in previous.split() if cleaned(w)]
    P = [cleaned(w) for w in praw]
    orig = [w for w in nxt.split() if cleaned(w)]
    N = [cleaned(w) for w in orig]
    for k in range(min(len(P), len(N)), 1, -1):
        for trim in range(0, 4):
            end = len(P) - trim
            if end - k < 0:
                continue
            suf = P[end - k:end]
            for j in range(0, 7):
                if j + k > len(N):
                    continue
                seg = N[j:j + k]
                m = sum(1 for a, b in zip(suf, seg) if a == b)
                if m >= max(2, -(-7 * k // 10)) and (suf[0] == seg[0] or m == k):
                    last = max((i for i in range(k) if suf[i] == seg[i]), default=k - 1)
                    anchor = end - k
                    already = j <= anchor and P[anchor - j:anchor] == N[:j]
                    kept_before = [] if already else orig[:j]
                    post = orig[j + last + 1:]
                    return " ".join(praw[:anchor] + kept_before + praw[anchor:] + post)
    return (previous + " " + nxt).strip()


def anchor_char_offset(inserted, anchor_word):
    """Char index in inserted where its word number anchor_word starts; None when absent."""
    def cleaned(w):
        return re.sub(r"^[^a-z0-9']+|[^a-z0-9']+$", "", w.lower())
    if anchor_word < 0:
        return None
    word = -1
    at = 0
    while at < len(inserted):
        while at < len(inserted) and inserted[at].isspace():
            at += 1
        if at >= len(inserted):
            break
        start = at
        while at < len(inserted) and not inserted[at].isspace():
            at += 1
        if cleaned(inserted[start:at]):
            word += 1
            if word == anchor_word:
                return start
    return None


def parse_log(path):
    slices = []
    recognised = []
    inserted = []
    whole = None
    start = 0
    with open(path) as f:
        for line in f:
            m = re.search(r"(handOn|final)\b(.*)", line)
            if m:
                rest = m.group(2)
                abs_start = re.search(r"absStart=(\d+)", rest)
                abs_end = re.search(r"absEnd=(\d+)", rest)
                if abs_start and abs_end:
                    lo, hi = int(abs_start.group(1)), int(abs_end.group(1))
                else:
                    end = int(re.search(r"end=(\d+)", rest).group(1)) if m.group(1) == "handOn" else int(re.search(r"count=(\d+)", rest).group(1))
                    lo = start
                    hi = start + end
                    if m.group(1) == "handOn":
                        start += int(re.search(r"keepFrom=(\d+)", rest).group(1))
                speech = "speech=true" in rest
                slices.append({"start": lo, "end": hi, "speech": speech})
            elif line.startswith("recognised:"):
                recognised.append(line[len("recognised:"):].strip())
            elif line.startswith("inserted-before-anchor:"):
                m2 = re.match(r"inserted-before-anchor: (\d+) (.*)", line.strip())
                if m2:
                    before_text = m2.group(2).strip()
                    joined = " ".join(inserted)
                    off = anchor_char_offset(joined, int(m2.group(1)))
                    if off is None:
                        inserted.append(before_text)
                    elif joined[:off].strip():
                        inserted = [(joined[:off].rstrip() + " " + before_text + " " + joined[off:].strip()).strip()]
                    else:
                        inserted = [(before_text + " " + joined[off:].strip()).strip()]
            elif line.startswith("inserted:"):
                inserted.append(line[len("inserted:"):].strip())
            elif line.startswith("whole:"):
                whole = line[len("whole:"):].strip()
    return slices, recognised, inserted, whole


class Decoder:
    def __init__(self, model_dir):
        import sherpa_onnx
        self.rec = sherpa_onnx.OfflineRecognizer.from_transducer(
            encoder=os.path.join(model_dir, "encoder.int8.onnx"),
            decoder=os.path.join(model_dir, "decoder.int8.onnx"),
            joiner=os.path.join(model_dir, "joiner.int8.onnx"),
            tokens=os.path.join(model_dir, "tokens.txt"),
            num_threads=4, sample_rate=16000, feature_dim=80,
            model_type="nemo_transducer")

    def decode(self, samples):
        audio = [0.0] * PAD + samples + [0.0] * PAD
        stream = self.rec.create_stream()
        stream.accept_waveform(16000, audio)
        self.rec.decode_stream(stream)
        return stream.result.text.strip()

    def decode_whole(self, samples):
        # One decode truncates on long recordings (observed past ~120 s),
        # which would blame the keyboard for words the reference never
        # reached. Over 120 s, decode 60 s windows stepped by 55 s and
        # dedupe the overlaps into one reference text.
        if len(samples) <= 120 * 16000:
            return self.decode(samples)
        joined = ""
        start = 0
        while start < len(samples):
            text = self.decode(samples[start:start + 60 * 16000])
            if text:
                joined = overlap_merge(joined, text)
            start += 55 * 16000
        return joined


def check_session(decoder, pcm_path):
    log_path = pcm_path[:-4] + ".log" if pcm_path.endswith(".pcm") else pcm_path + ".log"
    with open(pcm_path, "rb") as f:
        raw = f.read()
    samples = [s / 32768.0 for s in struct.unpack("<%dh" % (len(raw) // 2), raw)]
    result = {"session": os.path.basename(pcm_path), "samples": len(samples)}
    if not os.path.exists(log_path):
        result.update(status="unverifiable", why="no log beside the recording")
        return result
    slices, recognised, inserted, whole_logged = parse_log(log_path)
    speech_slices = [s for s in slices if s["speech"]]
    result["slices"] = len(slices)
    result["speech_slices"] = len(speech_slices)
    whole = decoder.decode_whole(samples)
    result["whole"] = whole
    if whole_logged is not None:
        result["whole_logged"] = whole_logged
    slice_texts = []
    empty = []
    for s in speech_slices:
        text = decoder.decode(samples[s["start"]:s["end"]])
        slice_texts.append(text)
        if not text:
            empty.append([s["start"], s["end"]])
    result["slice_texts"] = slice_texts
    result["empty_slices"] = empty
    # Slices overlap by design, so their texts are deduped before any
    # comparison; the host's own slice decodes are only a cross-check of
    # the chunking, since the phone retries dead slices on its own.
    joined = ""
    for t in slice_texts:
        if t:
            joined = overlap_merge(joined, t)
    result["slices_vs_whole_diff"] = word_diff(joined, whole)
    result["notes"] = []
    if len(samples) > 120 * 16000:
        result["notes"].append("over 120 s: whole reference decoded in 60 s windows")
    if recognised and len(recognised) != len(speech_slices):
        result["notes"].append("recognised log incomplete: %d lines for %d speech slices (pre-fix build?)" % (len(recognised), len(speech_slices)))
    if empty:
        result["notes"].append("host slice decodes empty: %s" % empty)
    if result["slices_vs_whole_diff"] >= 2:
        result["notes"].append("host slices differ from whole by %d words" % result["slices_vs_whole_diff"])
    anomalies = []
    blank = sum(1 for t in recognised if not t)
    if inserted:
        result["inserted"] = inserted
        result["inserted_vs_whole_diff"] = word_diff(" ".join(inserted), whole)
        result["whole_missing_from_inserted"] = missing_words(whole, " ".join(inserted))
        if result["whole_missing_from_inserted"] >= 2 and len(recognised) == len(speech_slices):
            anomalies.append("whole recording has %d words the field never got" % result["whole_missing_from_inserted"])
        # Blank stretches are not flagged separately here: the phone's
        # whole re-decode is only logged when it changes the text, and
        # any real loss from a blank stretch shows up as missing words
        # above against this whole decode.
    elif recognised:
        if len(recognised) != len(speech_slices):
            result["status"] = "unverifiable"
            result["why"] = "recognised log incomplete: %d lines for %d speech slices" % (len(recognised), len(speech_slices))
            result["anomalies"] = anomalies
            return result
        if blank and whole.strip():
            # Empty stretches lost nothing when the whole recording also
            # decodes empty (a cough or handling noise, not speech).
            anomalies.append("%d recognised stretches empty" % blank)
        result["recognised"] = recognised
        deduped = ""
        for t in recognised:
            if t:
                deduped = overlap_merge(deduped, t)
        result["recognised_vs_whole_diff"] = word_diff(deduped, whole)
        result["whole_missing_from_recognised"] = missing_words(whole, deduped)
        if result["whole_missing_from_recognised"] >= 3 and not blank:
            anomalies.append("whole recording has %d words recognition never got" % result["whole_missing_from_recognised"])
    elif not speech_slices:
        # Nothing was handed to recognition: correctly, nothing to lose.
        result["notes"].append("no speech slices recorded")
    else:
        result["status"] = "unverifiable"
        result["why"] = "no recognised or inserted text recorded in the log (pre-instrumentation session)"
        result["anomalies"] = anomalies
        return result
    if recognised:
        result.setdefault("recognised", recognised)
        if len(recognised) != len(speech_slices):
            result["status"] = "unverifiable"
            result["why"] = "recognised log incomplete: %d lines for %d speech slices" % (len(recognised), len(speech_slices))
            result["anomalies"] = anomalies
            return result
    result["status"] = "anomaly" if anomalies else "clean"
    result["anomalies"] = anomalies
    return result


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("sessions", nargs="+")
    ap.add_argument("--model-dir", default=os.environ.get("VOICE_MODEL_DIR", "."))
    ap.add_argument("--json-out")
    args = ap.parse_args()
    paths = []
    for s in args.sessions:
        if os.path.isdir(s):
            paths += sorted(os.path.join(s, f) for f in os.listdir(s) if f.endswith(".pcm"))
        else:
            paths.append(s)
    decoder = Decoder(args.model_dir)
    results = [check_session(decoder, p) for p in sorted(paths)]
    worst = 0
    for r in results:
        print("%s: %s" % (r["session"], r["status"]))
        for a in r.get("anomalies", []):
            print("  !", a)
        for a in r.get("notes", []):
            print("  -", a)
        if r["status"] == "anomaly":
            worst = max(worst, 2)
        elif r["status"] == "unverifiable":
            worst = max(worst, 1)
    if args.json_out:
        with open(args.json_out, "w") as f:
            json.dump(results, f, indent=1)
    return worst


if __name__ == "__main__":
    sys.exit(main())
