"""
clip_vision.py — what each clip LOOKS like, so its titles can be specific.

The publish kit writes titles from the transcript, which knows what is SAID but not
what is SEEN: a podcast studio, a street interview, a kitchen, a crowd laughing, text
on a whiteboard. This module gives every clip a short visual note for that prompt.

How: FFmpeg tiles four frames of the clip into one 2x2 "contact sheet", read straight
from the source video (one image per clip, so one model call per clip), and a
host-provided describer looks at it. On Android that describer is Gemini Nano running
on the phone through AICore: free, offline, no API quota. Anywhere without one (the
desktop Studio, phones without Nano) this module does nothing and titles are written
exactly as before.

Every failure degrades to "no visual note for this clip"; nothing here fails a job.
"""

import os
import re
import time

import providers

# Installed by the host (android/.../mobile_runtime.py). None means no on-device
# vision here, which is the normal state on the desktop.
#   DESCRIBER(image_path, prompt) -> {"ok": bool, "text": str, "reason": str, "fatal": bool}
#   STATUS() -> "available" | "downloading" | "downloadable" | "unavailable"
DESCRIBER = None
STATUS = None

# Longest side of one frame inside the 2x2 sheet. The model downsamples anyway;
# this keeps each sheet small (~60-120 KB) and the request fast.
_TILE_PX = 384
_NOTE_CHARS = 360

PROMPT = """These are 4 frames from ONE short video clip, in time order: top-left, top-right, bottom-left, bottom-right.
Describe what a viewer sees. Answer in English with exactly these four lines:
SCENE: the place and what is happening (max 15 words)
PEOPLE: how many people and what they are doing (max 15 words)
MOOD: the emotion or energy (max 6 words)
TEXT: any readable on-screen text, copied exactly, or none
Do not guess who anyone is. Only describe what is visible."""


def enabled() -> bool:
    if DESCRIBER is None:
        return False
    return (os.environ.get("ON_DEVICE_VISION", "1").strip().lower()
            not in ("0", "false", "off", "no"))


def contact_sheet(source: str, start: float, end: float, out_path: str, log) -> str:
    """Four evenly spaced frames of [start, end] tiled 2x2 into one JPEG, or None.

    The first and last 10% are skipped: clip edges sit on sentence boundaries, where a
    frame is often mid-blink, mid-gesture or mid-transition."""
    span = (float(end) - float(start)) * 0.8
    if span < 0.4:
        return None
    lead = (float(end) - float(start)) * 0.1
    tile = _TILE_PX
    vf = (f"fps={4.0 / span:.6f},"
          f"scale='if(gt(iw,ih),{tile},-2)':'if(gt(iw,ih),-2,{tile})',"
          "tile=2x2")
    cmd = ["ffmpeg", "-y", "-ss", f"{float(start) + lead:.3f}", "-t", f"{span:.3f}",
           "-i", source, "-an", "-vf", vf, "-frames:v", "1", "-q:v", "4", out_path]
    result = providers.run_cmd(cmd, timeout=120, retries=1, log=log, label="ffmpeg-sheet")
    if result.returncode == 0 and os.path.isfile(out_path) and os.path.getsize(out_path) > 1000:
        return out_path
    return None


_LINE = re.compile(r"^[\s*#-]*(SCENE|PEOPLE|MOOD|TEXT)[\s*]*[:\-][\s*]*(.+?)[\s*]*$", re.I | re.M)
_NO_TEXT = ("none", "no text", "n/a", "nothing", "no readable text", "")


def note_from(text: str) -> str:
    """The describer's answer as one compact line for the title prompt.

    Small on-device models drift from the requested format, so the four labelled
    lines are used when present and the plain answer otherwise."""
    found = {}
    for key, value in _LINE.findall(text or ""):
        found.setdefault(key.upper(), " ".join(value.split()))
    if found:
        parts = []
        for key in ("SCENE", "PEOPLE", "MOOD", "TEXT"):
            value = found.get(key, "")
            if key == "TEXT" and value.strip(" .'\"").lower() in _NO_TEXT:
                continue
            if value:
                parts.append(f"{key.lower()}: {value}")
        note = "; ".join(parts)
    else:
        note = " ".join((text or "").split())
    return note[:_NOTE_CHARS].strip()


def annotate(briefs: list, raw_clips: list, job_dir: str, log, status_callback=None) -> int:
    """Add brief["visual"] to every clip the describer can see. Returns how many got one.

    `briefs` are publish-kit briefs ({index, ...}); `raw_clips` carry each clip's
    source video and [start, end] inside it."""
    if not enabled() or not briefs:
        return 0
    try:
        state = str(STATUS()) if STATUS else "available"
    except Exception as e:
        state = f"unavailable ({e})"
    if state != "available":
        later = " It will be used once the model finishes downloading." \
            if state in ("downloading", "downloadable") else ""
        log.log(f"  On-device vision skipped: Gemini Nano is {state}.{later}")
        return 0

    sources = {rc.get("index"): rc for rc in raw_clips}
    sheet_dir = os.path.join(job_dir, "vision")
    os.makedirs(sheet_dir, exist_ok=True)
    deadline = time.monotonic() + float(os.environ.get("VISION_BUDGET", "300"))
    done = 0
    for n, brief in enumerate(briefs, 1):
        if providers.CANCEL_CHECK is not None:
            providers.CANCEL_CHECK()
        if time.monotonic() > deadline:
            log.log(f"  On-device vision: time budget used up after {n - 1} clip(s); "
                    "the rest get transcript-only titles.")
            break
        idx = brief.get("index")
        rc = sources.get(idx) or {}
        source = rc.get("raw_path") or ""
        if rc.get("start") is None or rc.get("end") is None or not os.path.isfile(source):
            continue
        if status_callback:
            status_callback(f"Looking at clip {n}/{len(briefs)} with on-device AI...")
        sheet = contact_sheet(source, rc["start"], rc["end"],
                              os.path.join(sheet_dir, f"clip_{idx}.jpg"), log)
        if not sheet:
            log.log(f"   Clip {idx}: could not grab frames — no visual note")
            continue
        try:
            result = DESCRIBER(sheet, PROMPT) or {}
        except Exception as e:
            result = {"ok": False, "reason": str(e), "fatal": True}
        finally:
            try:
                os.remove(sheet)
            except OSError:
                pass
        if result.get("ok"):
            note = note_from(result.get("text"))
            if note:
                brief["visual"] = note
                done += 1
                log.log(f"   Clip {idx}: {note}")
            continue
        log.log(f"   Clip {idx}: no visual note ({result.get('reason') or 'unknown error'})")
        if result.get("fatal"):
            log.log("  On-device vision stopped for this job; remaining clips get "
                    "transcript-only titles.")
            break
    log.log(f"  Visual notes: {done}/{len(briefs)} clip(s)")
    return done
