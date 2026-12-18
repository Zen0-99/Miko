"""Kitten-TTS-2 C++ chapter renderer — same render() seam as miko_render.

Locked pipeline (.planning/notes/tts-engine-audition.md, user-approved):
  paragraph_texts (app-identical segmentation) -> tag pass (<pause> only,
  curated per chapter) -> ONE kitten-tts.exe --text-file batch run per
  chapter (deterministic seed) -> per-paragraph cleanup (edge trim,
  trailing-fragment cut, word-split collapse, pause extension) -> stitch
  with paragraph gaps -> ffmpeg master chain -> AAC m4a + MikoTTS uuid
  manifest atom (paragraphOffsetsMs for read-along).

Decoder: default only (student_w4 rejected by ear; student_w8 approved for
quality but not locked — set KITTEN_ASSETS to the w8 dir to use it).

Env:
  KITTEN_EXE       path to kitten-tts.exe
  KITTEN_ASSETS    prepared assets dir (config.json, decoder.pt, voices.json)
  KITTEN_TORCH_LIB dir holding torch DLLs (prepended to PATH for the child)
  KITTEN_VOICE     voice name in voices.json (default Lily)
  KITTEN_SEED      sampling seed (default 23 — the approved audition seed)
  KITTEN_THREADS   LM threads (default 8; scaling is flat-to-negative past it)
  KITTEN_WORK      parent dir for per-chapter work dirs (lines.txt, pNNNN.wav,
                   report.json, stitch.wav, chapter logs)
"""
import json
import os
import re
import struct
import subprocess
import sys
import wave
from pathlib import Path

import numpy as np

import miko_render  # paragraph_texts + MIKO_UUID (ort stays lazy)

_VA = Path(os.environ.get(
    "KITTEN_AUDITION_DIR",
    r"C:\Users\karol\AppData\Local\Temp\voice_audition"))
KITTEN_EXE = os.environ.get(
    "KITTEN_EXE",
    str(_VA / "kitten-tts-2-cpp" / "build" / "bin" / "Release" / "kitten-tts.exe"))
KITTEN_ASSETS = os.environ.get("KITTEN_ASSETS", str(_VA / "apgte" / "assets-default"))
KITTEN_TORCH_LIB = os.environ.get(
    "KITTEN_TORCH_LIB",
    str(_VA / "kitten-build" / "Lib" / "site-packages" / "torch" / "lib"))
VOICE = os.environ.get("KITTEN_VOICE", "Lily")
PRESET = os.environ.get("KITTEN_PRESET", "expressive")
SEED = int(os.environ.get("KITTEN_SEED", "23"))
THREADS = int(os.environ.get("KITTEN_THREADS", "8"))
WORK_ROOT = Path(os.environ.get(
    "KITTEN_WORK",
    str(Path(miko_render.REPO_ROOT) / "miko-render-cache" / "kitten")))

SR = 24000            # kitten output rate
GAP_S = 1.1           # default inter-paragraph gap (was 0.35 — too tight)
CONTAINER_SR = 44100  # AAC container rate (matches supertonic renders)

# Curated tag maps keyed by chapter file basename (ported from the torch-era
# render_chapters.py TAGS). pauses: idx -> 'lead'|'trail'; insert: idx ->
# [(find, replace)] for mid-paragraph <pause> placement; gaps: idx -> seconds
# after that paragraph.
CHAPTER_TAGS = {
    "CH.Book 6 18: Clout": {
        "pauses": {31: "lead", 52: "lead"},
        "insert": {94: [("softly said,", "softly said, <pause>")]},
        "gaps": {31: 1.2},  # timeskip to the parlour scene
    },
}

# End-of-input skip: when the engine text ends at a torn word the model can
# abandon the remainder and confabulate the (often memorized) next paragraph
# instead of emitting speech_end. Appending the real next sentence as an
# "anchor" keeps it on the rails — the overrun is real text that _crop_anchor
# removes. Last paragraph gets a discardable sponge sentence.
SPONGE = "He paused."
ANCHOR_MS_PER_CHAR = 0.054  # calibrated: 38-char anchor -> ~2.06s tail


def first_sentence(text):
    """Anchor text: first sentence of the next paragraph (capped — a truncated
    anchor is fine, the model just keeps reading it and we crop it anyway)."""
    m = re.search(r'[.!?]["\'\)\]]?\s', text)
    s = (text[:m.end()] if m else text).strip()
    return s[:120]

# Pre-loudnorm chain shared by measure + apply passes. loudnorm runs
# TWO-PASS with linear=true: single-pass loudnorm is dynamic and pumps
# quiet regions (that was the "shh" at pauses — it amplified the pause
# noise floor into audibility).
MASTER_PRE = (
    "highpass=f=55,"
    "aresample=48000,"
    "aexciter=amount=2:drive=6:freq=6500:ceil=18000,"
    "treble=g=2.5:f=8000,"
    "acompressor=threshold=-20dB:ratio=2:attack=20:release=200"
)
MASTER_TARGET = "I=-18:TP=-2:LRA=11"


def tagged_items(paras, title, anchored=True):
    """(engine_text, gap_after, anchor_chars) per paragraph. Engine text
    carries <pause> tags plus the next-paragraph anchor; the manifest keeps
    the clean paragraph text."""
    cfg = CHAPTER_TAGS.get(title, {})
    items = []
    for i, text in enumerate(paras):
        t = text
        for anchor, ins in cfg.get("insert", {}).get(i, []):
            t = t.replace(anchor, ins, 1)
        mode = cfg.get("pauses", {}).get(i)
        if mode == "lead":
            t = "<pause> " + t
        elif mode == "trail":
            t += " <pause>"
        anchor = ""
        if anchored:
            anchor = first_sentence(paras[i + 1]) if i + 1 < len(paras) else SPONGE
            t += " <pause> " + anchor
        items.append((t, cfg.get("gaps", {}).get(i, GAP_S), len(anchor)))
    return items


def read_wav(path):
    import soundfile as sf  # runner writes float32 wavs; wave can't read tag 3
    x, sr = sf.read(str(path), dtype="float32")
    if x.ndim > 1:
        x = x.mean(axis=1)
    return x, sr


def write_wav(path, pcm, sr):
    pcm16 = (np.clip(pcm, -1, 1) * 32767).astype("<i2")
    with wave.open(str(path), "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(sr)
        w.writeframes(pcm16.tobytes())


def _speech_bounds(x, sr):
    """First/last index where 10ms RMS exceeds 2% of peak — edge trim.
    120ms pad keeps the model's natural in/out-breaths (they sit under the
    2% envelope but are audible)."""
    win = max(1, int(sr * 0.010))
    env = np.sqrt(np.convolve(x * x, np.ones(win) / win, "same"))
    thr = max(env.max() * 0.02, 1e-4)
    idx = np.nonzero(env > thr)[0]
    if len(idx) == 0:
        return 0, len(x)
    pad = int(sr * 0.12)
    return max(0, idx[0] - pad), min(len(x), idx[-1] + pad)


def _zero_runs(x, sr, floor=1e-4, min_ms=150):
    """(start, end) index pairs of hard-digital-zero runs >= min_ms."""
    mask = np.abs(x) < floor
    d = np.diff(mask.astype(np.int8))
    starts = ([0] if mask[0] else []) + list(np.nonzero(d == 1)[0] + 1)
    ends = list(np.nonzero(d == -1)[0] + 1) + ([len(x)] if mask[-1] else [])
    n = int(sr * min_ms / 1000)
    return [(s, e) for s, e in zip(starts, ends) if e - s >= n]


def _crop_anchor(x, sr, anchor_chars):
    """Cut an anchored paragraph's overrun: the engine text's appended
    anchor renders as tail speech after the real text ends. Boundary = the
    last internal low run (>=250ms) whose trailing speech is ~the anchor's
    expected duration. Fallback (model overran past the anchor): the run
    nearest to len(x) - 1.15*expected. Cut just inside the gap + 150ms fade.
    Returns (pcm, note|None)."""
    if not anchor_chars:
        return x, None
    exp = anchor_chars * ANCHOR_MS_PER_CHAR
    runs = _zero_runs(x, sr, min_ms=250)
    edge = int(sr * 0.05)
    cands = []
    for s, e in runs:
        if s <= edge or e >= len(x) - edge:
            continue
        tail = np.count_nonzero(np.abs(x[e:]) > 1e-3) / sr
        if 0.30 <= tail <= exp * 1.5 + 0.4:
            cands.append((abs(tail - exp), s, tail))
    if cands:
        _, s, tail = min(cands)
        note = f"anchorcrop {s / sr:.2f}s tail{tail:.2f}s"
    else:
        target = len(x) - int(sr * exp * 1.15)
        near = [(abs(s - target), s) for s, e in runs
                if edge < s < len(x) - edge
                and abs(s - target) < int(sr * 2.5)]
        if not near:
            return x, "anchorcrop-MISS"
        _, s = min(near)
        note = f"anchorcrop~ {s / sr:.2f}s"
    y = x[:s + int(sr * 0.03)].copy()
    fade = int(sr * 0.15)
    if len(y) > fade:
        y[-fade:] *= np.linspace(1, 0, fade)
    return y, note


def clean_paragraph(x, sr, anchor_chars=0):
    """Locked cleanup rules:
    - anchor overrun crop (anchored renders only)
    - edge-trim silence (2% RMS envelope, 120ms pad)
    - a hard-zero run >300ms whose remaining trailing speech is <1s is a
      stray-fragment artifact: cut at run start + 80ms fade
    - chunk seams (~160ms gap + contextless slow-ramp onset, ramp p90<0.02)
      get extended to a real sentence pause (~0.55s)
    - other internal low-runs: splitfix collapse for word tears, pause
      extension for legit pauses (see loop comments)
    Returns (cleaned_pcm, notes list)."""
    notes = []
    lo, hi = _speech_bounds(x, sr)
    x = x[lo:hi]
    x, note = _crop_anchor(x, sr, anchor_chars)
    if note:
        notes.append(note)
    if len(x) < sr // 4:
        return x, ["empty"]

    speech_rms = float(np.sqrt(np.mean(x[x != 0] ** 2))) if np.any(x != 0) else 0.05
    runs = _zero_runs(x, sr)
    if not runs:
        return x, notes

    # trailing fragment rule: last run followed by <1s of speech -> cut it
    s, e = runs[-1]
    tail = x[e:]
    tail_speech = np.count_nonzero(np.abs(tail) > 1e-3) / sr
    if (e - s) >= int(sr * 0.300) and 0 < tail_speech < 1.0:
        fade = int(sr * 0.080)
        out = x[:s].copy()
        if len(out) > fade:
            out[-fade:] *= np.linspace(1, 0, fade)
        notes.append(f"tailcut {s / sr:.2f}s+{(len(x) - s) / sr:.2f}s")
        x = out
        runs = _zero_runs(x, sr)

    # Internal low-energy runs: classify and treat. Two artifact classes:
    # - word-split: run >=250ms whose resumption does NOT slam back — a
    #   sub-audible smear (ramp rms <0.01) for >80ms before the word lands.
    #   The model tore a word apart ("trusted sec- ... -ond"). Collapse
    #   gap+ramp to a ~90ms stop-beat.
    # - legit pause: fast resumption. Extend modestly — sentence-ish runs
    #   (>=0.4s) +0.35s, mid runs (0.25-0.4s) +0.20s. Shorter runs are
    #   inter-word beats, left alone. Extensions insert zeros — the model's
    #   own floor is ~-100dB, inaudible either way.
    if runs:
        edge = int(sr * 0.05)
        internal = [(s, e) for s, e in runs if s > edge and e < len(x) - edge]
        if internal:
            win = max(1, int(sr * 0.010))
            env = np.sqrt(np.convolve(x * x, np.ones(win) / win, "same"))
            look = int(sr * 0.30)
            parts, cur, fade_ins = [], 0, []
            for s, e in internal:
                if s < cur:
                    continue
                dur = (e - s) / sr
                post = float(env[e:e + look].max(initial=0))
                onset = 0.0
                if post > 0:
                    rel = np.nonzero(env[e:e + look] > 0.25 * post)[0]
                    onset = rel[0] / sr if len(rel) else look / sr
                # p90 of the ramp region — max() catches the boundary slam
                # via env window smear; p90 reads the ramp's true level.
                ramp_seg = env[e:e + int(onset * sr)]
                ramp_rms = float(np.percentile(ramp_seg, 90)) if len(ramp_seg) else 0.0
                parts.append(x[cur:s])
                if 0.09 <= dur <= 0.22 and onset > 0.08 and ramp_rms < 0.02:
                    # chunk seam: ~160ms join gap + contextless cold-start
                    # onset — extend to a real sentence pause
                    parts.append(np.zeros(int(sr * 0.55), np.float32))
                    cur = e
                    notes.append(f"seam+ {s / sr:.2f}s ->550ms")
                elif dur >= 0.25 and onset > 0.08 and ramp_rms < 0.01:
                    keep = int(sr * 0.09)
                    parts.append(np.zeros(keep, np.float32))
                    fade_ins.append(sum(len(p) for p in parts))
                    cur = e + int(onset * sr)
                    notes.append(
                        f"splitfix {s / sr:.2f}s dur{dur * 1000:.0f} "
                        f"onset{onset * 1000:.0f}")
                elif dur >= 0.40:
                    add = int(min(0.35, 1.5 - dur) * sr)
                    parts.append(x[s:e])
                    parts.append(np.zeros(max(add, 0), np.float32))
                    cur = e
                    notes.append(f"pause+ {s / sr:.2f}s +{add * 1000 / sr:.0f}ms")
                elif dur >= 0.25:
                    add = int(sr * 0.20)
                    parts.append(x[s:e])
                    parts.append(np.zeros(add, np.float32))
                    cur = e
                    notes.append(f"beat+ {s / sr:.2f}s +200ms")
                else:
                    parts.append(x[s:e])
                    cur = e
            parts.append(x[cur:])
            x = np.concatenate(parts)
            k = int(sr * 0.015)
            for pos in fade_ins:
                kk = min(k, len(x) - pos)
                if kk > 0:
                    x[pos:pos + kk] *= np.linspace(0, 1, kk)
    return x, notes


def run_batch(lines, workdir, log):
    """One kitten-tts.exe process for the whole chapter -> pNNNN.wav files
    + report.json in workdir."""
    txt = workdir / "lines.txt"
    txt.write_text("\n".join(lines) + "\n", encoding="utf-8")
    env = os.environ.copy()
    env["PATH"] = KITTEN_TORCH_LIB + os.pathsep + env.get("PATH", "")
    cmd = [KITTEN_EXE, "--text-file", str(txt), "--output", str(workdir),
           "--assets", KITTEN_ASSETS, "--voice", VOICE, "--preset", PRESET,
           "--seed", str(SEED), "--threads", str(THREADS)]
    log.write(" ".join(cmd) + "\n")
    log.flush()
    proc = subprocess.Popen(
        cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
        text=True, encoding="utf-8", errors="replace", env=env)
    for line in proc.stdout:
        log.write(line)
        if line.startswith("kitten-tts:"):   # heartbeat lines to console
            print("   " + line.rstrip(), flush=True)
        log.flush()
    rc = proc.wait()
    if rc != 0:
        raise RuntimeError(f"kitten-tts exited {rc} (see {workdir}/run.log)")


def master_to_m4a(wav_path, m4a_path):
    """Documented mastering chain (tts-engine-audition.md): hp 55Hz -> 48k ->
    aexciter amt2/drv6/f6.5k/ceil18k -> +2.5dB@8k shelf -> 2:1 comp ->
    loudnorm -18 LUFS TP-2 -> AAC.
    loudnorm is measured on pass 1 and applied with linear=true on pass 2:
    constant chapter-wide gain, no dynamic pumping of quiet regions."""
    m = subprocess.run(
        ["ffmpeg", "-y", "-i", str(wav_path),
         "-af", f"{MASTER_PRE},loudnorm={MASTER_TARGET}:print_format=json",
         "-f", "null", "-"],
        check=True, capture_output=True, text=True)
    measured = json.loads(
        m.stderr[m.stderr.rindex("{"):m.stderr.rindex("}") + 1])
    ln = (
        f"loudnorm={MASTER_TARGET}"
        f":measured_I={measured['input_i']}"
        f":measured_TP={measured['input_tp']}"
        f":measured_LRA={measured['input_lra']}"
        f":measured_thresh={measured['input_thresh']}"
        f":offset={measured['target_offset']}"
        ":linear=true"
    )
    subprocess.run(
        ["ffmpeg", "-y", "-i", str(wav_path), "-af", f"{MASTER_PRE},{ln}",
         "-c:a", "aac", "-b:a", "96k", "-ac", "1", "-ar", str(CONTAINER_SR),
         str(m4a_path)],
        check=True, capture_output=True)


def append_manifest(m4a_path, manifest):
    payload = json.dumps(manifest, ensure_ascii=False).encode("utf-8")
    atom = struct.pack(">I", 24 + len(payload)) + b"uuid" + miko_render.MIKO_UUID + payload
    with open(m4a_path, "ab") as f:
        f.write(atom)


def render(txt_path, m4a_path, title):
    """Drop-in replacement for miko_render.render() — same signature,
    consumes the app's chapter .txt, produces the app's .m4a + manifest."""
    return _render(txt_path, m4a_path, title, synth=True)


def rebuild(txt_path, m4a_path, title):
    """Same as render() but reuses the existing p*.wav files in the chapter
    workdir — re-clean + re-stitch + re-master only (no TTS synth)."""
    return _render(txt_path, m4a_path, title, synth=False)


def _render(txt_path, m4a_path, title, synth):
    raw = open(txt_path, encoding="utf-8").read()
    paras = miko_render.paragraph_texts(raw)
    if not paras:
        raise RuntimeError(f"no paragraphs extracted from {txt_path}")
    items = tagged_items(paras, title)
    base = os.path.splitext(os.path.basename(m4a_path))[0]
    workdir = WORK_ROOT / base
    workdir.mkdir(parents=True, exist_ok=True)
    log = open(workdir / "run.log", "a", encoding="utf-8", buffering=1)
    log.write(f"\n===== {title} ({len(items)} paragraphs){'' if synth else ' REBUILD'} =====\n")
    print(f"{len(paras)} paragraphs -> {workdir}", flush=True)

    meta_path = workdir / "meta.json"
    if synth:
        run_batch([re.sub(r"\s+", " ", t).strip() for t, _, _ in items],
                  workdir, log)
        meta_path.write_text(json.dumps(
            {"anchors": {str(i): a for i, (_, _, a) in enumerate(items)}}),
            encoding="utf-8")
    anchors = {}
    if meta_path.exists():
        anchors = json.loads(meta_path.read_text(encoding="utf-8")).get("anchors", {})

    wavs = sorted(workdir.glob("p*.wav"))
    if len(wavs) != len(items):
        raise RuntimeError(
            f"{title}: expected {len(items)} wavs, found {len(wavs)} in {workdir}")

    parts, offsets_ms, cursor = [], [], 0
    for i, (wav_path, (_, gap, anchor)) in enumerate(zip(wavs, items)):
        x, sr = read_wav(wav_path)
        if sr != SR:
            raise RuntimeError(f"{wav_path}: sample rate {sr} != {SR}")
        x, notes = clean_paragraph(x, sr, anchor_chars=anchors.get(str(i), 0))
        if notes:
            log.write(f"  p{i:04d} cleanup: {', '.join(notes)}\n")
        offsets_ms.append(round(cursor * 1000 / sr))
        parts.append(x)
        cursor += len(x)
        if i != len(items) - 1:
            g = np.zeros(int(sr * gap), np.float32)
            parts.append(g)
            cursor += len(g)
        if i % 20 == 0 or i == len(items) - 1:
            print(f"  stitch {i + 1}/{len(items)}  {cursor / sr / 60:.1f} min",
                  flush=True)

    audio = np.concatenate(parts)
    stitched = workdir / "stitched.wav"
    write_wav(stitched, audio, SR)
    master_to_m4a(stitched, m4a_path)

    duration_ms = round(len(audio) * 1000 / SR)
    manifest = {
        "version": 1, "voice": f"kitten2cpp:{VOICE}:{PRESET}",
        "engine": "kitten-tts-2-cpp",
        "chapterTitle": title, "sampleRate": CONTAINER_SR, "speechRate": 1.0,
        "pitch": 1.0,
        "durationMs": duration_ms, "paragraphOffsetsMs": offsets_ms,
        "paragraphTexts": paras, "text": "\n\n".join(paras),
        "sourceSampleRate": SR,
    }
    append_manifest(m4a_path, manifest)
    log.write(f"done: {m4a_path} {duration_ms / 60000:.1f} min\n")
    log.close()
    print(f"done: {m4a_path}  {duration_ms / 60000:.1f} min audio", flush=True)
    return manifest


def flagged_paragraphs(workdir):
    """End-of-input tear+skip detection on existing wavs. Signature: an
    internal low run >=400ms whose resumption ramps sub-audibly (p90<0.01)
    for >80ms, sitting in the back half of the paragraph with >1s of speech
    still after it — the model dropped the remainder and free-continued.
    Returns [(para_idx, run_start_s, tail_speech_s)]."""
    flags = []
    for wav in sorted(Path(workdir).glob("p*.wav")):
        x, sr = read_wav(wav)
        if len(x) < sr:
            continue
        win = max(1, int(sr * 0.010))
        env = np.sqrt(np.convolve(x * x, np.ones(win) / win, "same"))
        edge = int(sr * 0.05)
        last = None
        for s, e in _zero_runs(x, sr):
            dur = (e - s) / sr
            if s <= edge or e >= len(x) - edge or dur < 0.40:
                continue
            post = env[e:e + int(0.30 * sr)]
            post_max = float(post.max(initial=0))
            if post_max <= 0:
                continue
            rel = np.nonzero(post > 0.25 * post_max)[0]
            onset = rel[0] / sr if len(rel) else 0.30
            ramp = env[e:e + int(onset * sr)]
            ramp_p90 = float(np.percentile(ramp, 90)) if len(ramp) else 0.0
            if onset > 0.08 and ramp_p90 < 0.01:
                last = (s, e)
        if last:
            tail = np.count_nonzero(np.abs(x[last[1]:]) > 1e-3) / sr
            if tail > 1.0 and last[0] / len(x) >= 0.55:
                flags.append((int(wav.stem[1:]), last[0] / sr, tail))
    return flags


def rerender(txt_path, m4a_path, title, indices):
    """Re-render specific paragraphs (anchored engine text) into the chapter
    workdir: replaces pNNNN.wav and records anchor lengths in meta.json so
    the rebuild pass crops the overrun."""
    raw = open(txt_path, encoding="utf-8").read()
    paras = miko_render.paragraph_texts(raw)
    items = tagged_items(paras, title)
    base = os.path.splitext(os.path.basename(m4a_path))[0]
    workdir = WORK_ROOT / base
    tmp = workdir / "rerun"
    tmp.mkdir(exist_ok=True)
    for f in tmp.glob("p*.wav"):
        f.unlink()
    log = open(workdir / "run.log", "a", encoding="utf-8", buffering=1)
    log.write(f"\n-- rerender paragraphs {indices} --\n")
    run_batch([re.sub(r"\s+", " ", items[i][0]).strip() for i in indices],
              tmp, log)
    wavs = sorted(tmp.glob("p*.wav"))
    if len(wavs) != len(indices):
        raise RuntimeError(f"{title}: rerender expected {len(indices)} wavs, "
                           f"found {len(wavs)}")
    for k, i in enumerate(indices):
        os.replace(wavs[k], workdir / f"p{i:04d}.wav")
    meta = {}
    mp = workdir / "meta.json"
    if mp.exists():
        meta = json.loads(mp.read_text(encoding="utf-8"))
    meta.setdefault("anchors", {}).update(
        {str(i): items[i][2] for i in indices})
    mp.write_text(json.dumps(meta), encoding="utf-8")
    log.write(f"rerender done: {indices}\n")
    log.close()


if __name__ == "__main__":
    import time
    if len(sys.argv) >= 3:
        t0 = time.time()
        render(sys.argv[1], sys.argv[2],
               sys.argv[3] if len(sys.argv) > 3
               else os.path.splitext(os.path.basename(sys.argv[1]))[0])
        print(f"  render wall: {(time.time() - t0) / 60:.1f} min")
    else:
        print(__doc__)
