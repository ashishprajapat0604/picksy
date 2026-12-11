"""
providers.py — provider-agnostic, fault-tolerant building blocks shared by
select_clips.py and burn_subtitles.py.

The goal is ROBUSTNESS: a single provider hiccup (Groq/Deepgram 500s, rate
limits, network blips) must never sink a job. Every capability here is a
*chain* of independent providers that are tried in order until one succeeds.

Capabilities
------------
  chat()                  Text/JSON completion. Chain: Gemini -> Groq ->
                          OpenRouter. Order: CHAT_ORDER env.
  transcribe_audio()      Word-level transcription. Chain: Deepgram nova-3 ->
                          Groq Whisper -> local faster-whisper (offline).
                          Order: TRANSCRIBE_ORDER env.
  run_cmd()               subprocess with a timeout and retry/backoff, so a
                          transient ffmpeg/yt-dlp failure is retried instead of
                          killing the job.
  select_video_encoder()  Picks the fastest available ffmpeg encoder
                          (NVENC -> AMF -> QSV -> libx264), with a hard CPU
                          fallback that ALWAYS works.
  provider_status()       What is actually configured/reachable right now —
                          powers the UI's provider badges.

All functions degrade gracefully: missing API key / missing package / provider
error simply moves on to the next link in the chain.
"""

import os
import re
import json
import time
import shutil
import subprocess
import threading

import joblog

# Load .env here rather than only in app.py: every entry point (the server, the
# burn_subtitles.py CLI, run.py's self-test) imports this module, so keys are
# always present no matter how the pipeline is started.
try:
    from dotenv import load_dotenv
    load_dotenv(os.path.join(os.path.dirname(os.path.abspath(__file__)), ".env"))
except Exception:
    pass


# ─────────────────────────────────────────────────────────────
# Small logging shim so this module works with or without the
# DiagnosticLog objects used elsewhere (it only needs `.log`).
# ─────────────────────────────────────────────────────────────

def _say(log, msg):
    try:
        if log is not None:
            log.log(msg)
        else:
            print(msg)
    except Exception:
        print(msg)


# ─────────────────────────────────────────────────────────────
# CHAT  (Google Gemini  ->  Groq  ->  OpenRouter)
#
# Free tiers are the whole budget here, so the chain is built for them:
#   1. A busy model (429/5xx) is put on a COOLDOWN and the chain moves on at once
#      instead of sleeping on it. Later calls in the same job skip it until the
#      cooldown ends, so a 12-chunk selection pays for "Gemini is overloaded" once,
#      not twelve times. Short waits (Groq's token window often reopens in a few
#      seconds) are still waited out in place: moving on would only cost a worse model.
#   2. A retired model (404) is DEAD for the rest of the process, and Groq and
#      OpenRouter are asked which models really exist. In 2026 Groq dropped its Llama
#      models and OpenRouter its free Llama, which silently left Gemini with no working
#      fallback at all; an upstream retirement now costs nothing.
#   3. In json_mode an answer that does not parse counts as a failure, so the next
#      provider gets a turn instead of the caller getting junk.
#   4. If EVERY provider is cooling down, chat() waits for the first one to recover
#      (up to CHAT_PATIENCE seconds) instead of failing the job.
# ─────────────────────────────────────────────────────────────

# Groq's free chat models, best reasoning first. All three share the free tier's
# 8k tokens/minute, so CHAT_CHUNK_CHARS sizes Groq's transcript chunks to fit.
DEFAULT_GROQ_MODELS = ["openai/gpt-oss-120b", "qwen/qwen3.8-27b", "openai/gpt-oss-20b"]

# Tried after OPENROUTER_MODEL. Free ids churn often: the live model list prunes these,
# and when none survive the largest-context free models stand in.
DEFAULT_OPENROUTER_MODELS = ["nvidia/nemotron-3-ultra-550b-a55b:free",
                             "google/gemma-4-31b-it:free",
                             "google/gemma-4-26b-a4b-it:free"]

# Retired ids that may still sit in a .env or a saved UI setting, mapped forward.
RETIRED_MODELS = {
    "llama-3.3-70b-versatile": "openai/gpt-oss-120b",
    "llama-3.1-8b-instant": "openai/gpt-oss-20b",
}

_AUTH_ERRORS = (401, 403)
# "Trying again will not help" for the transcription engines (bad key or request).
# Also read by the Android runtime's Deepgram client, so keep the name.
_NON_RETRYABLE = (400, 401, 403)

_COOLDOWN = {}   # (provider, model) -> time.monotonic() when it may be tried again
_STRIKES = {}    # (provider, model) -> busy failures in a row; each doubles the next rest
_DEAD = set()    # (provider, model) that 404'd: retired, never retried this process
_LIVE = {}       # provider -> the model ids it reports, or None when the list failed
_health_lock = threading.Lock()

# Optional hook, called while chat() waits out a cooldown, so a host (the Android
# runtime) can abort a cancelled job instead of sleeping through it.
CANCEL_CHECK = None


def _env_float(name, default):
    try:
        return float(os.environ.get(name, default))
    except (TypeError, ValueError):
        return float(default)


def _usable(provider, model):
    if (provider, model) in _DEAD:
        return False
    with _health_lock:
        return _COOLDOWN.get((provider, model), 0.0) <= time.monotonic()


def _cool_down(provider, model, seconds, log, why):
    """Rest a failing model. Repeat failures double the rest (up to 15 minutes, or the
    provider's own longer wait): an overloaded Gemini model often stays overloaded for
    an hour, and re-checking it every 30s would tax every call of a long job."""
    with _health_lock:
        strikes = _STRIKES.get((provider, model), 0)
        _STRIKES[(provider, model)] = strikes + 1
        base = max(5.0, float(seconds))
        seconds = min(max(base, min(base * 2 ** min(strikes, 6), 900.0)), 3600.0)
        _COOLDOWN[(provider, model)] = time.monotonic() + seconds
    _say(log, f"    [chat] {provider} {model} {why} — resting it {seconds:.0f}s, moving on")
    joblog.ai("chat", provider, model, ok=False, detail=f"{why}; cooldown {seconds:.0f}s")


def _recovered(provider, model):
    with _health_lock:
        _STRIKES.pop((provider, model), None)


def _mark_dead(provider, model, log):
    _DEAD.add((provider, model))
    _say(log, f"    [chat] {provider} model '{model}' is retired (404) — skipping it from now on")
    joblog.ai("chat", provider, model, ok=False, detail="404 retired model")


def _next_recovery(providers):
    """Seconds until the first cooling model of these providers is usable, or None."""
    now = time.monotonic()
    with _health_lock:
        pending = [until - now for (prov, model), until in _COOLDOWN.items()
                   if prov in providers and until > now and (prov, model) not in _DEAD]
    return min(pending) if pending else None


def _is_timeout(error):
    """True for a request that hung until its timeout (socket, urllib or httpx)."""
    import socket
    if isinstance(error, (TimeoutError, socket.timeout)):
        return True
    reason = getattr(error, "reason", None)          # urllib wraps it in URLError
    return isinstance(reason, (TimeoutError, socket.timeout)) or "timed out" in str(error).lower()


def _rest_for(status, wait, body=""):
    """How long a busy model should rest before it is tried again."""
    text = (body or "").lower()
    if status == 429 and ("perday" in text or "per day" in text or "daily" in text):
        return 3600.0                     # a daily quota will not come back in a minute
    if wait:
        return wait
    return 60.0 if status == 429 else 30.0


_THINK_BLOCK = re.compile(r"<think>.*?</think>", re.S | re.I)


def _clean(text):
    """Drop reasoning a model wrote inline (<think>…</think>) ahead of its answer."""
    text = _THINK_BLOCK.sub("", text or "")
    open_at = text.lower().find("<think>")
    if open_at != -1:                     # unterminated: the answer never arrived
        text = text[:open_at]
    return text.strip()


def _parses_as_json(text):
    """Lenient check, matching what the callers' own parsers tolerate: code fences,
    or prose around a single JSON object/array."""
    t = (text or "").strip()
    if t.startswith("```"):
        t = re.sub(r"^```[a-zA-Z]*\s*|\s*```$", "", t).strip()
    candidates = [t]
    for open_ch, close_ch in (("{", "}"), ("[", "]")):
        start, end = t.find(open_ch), t.rfind(close_ch)
        if 0 <= start < end:
            candidates.append(t[start:end + 1])
    for candidate in candidates:
        try:
            json.loads(candidate)
            return True
        except ValueError:
            continue
    return False


def _retry_after_seconds(err, fallback):
    """How long a provider asked us to wait after a 429, read from its own headers.

    Groq's free tier is token-per-minute limited, and it says exactly how long the
    caller must wait. Capped so a pathological value cannot stall the pipeline."""
    headers = getattr(getattr(err, "response", None), "headers", None) or \
              getattr(err, "headers", None) or {}
    for name in ("retry-after", "x-ratelimit-reset-tokens", "x-ratelimit-reset-requests"):
        try:
            raw = (headers.get(name) or "").strip()
        except Exception:
            raw = ""
        if not raw:
            continue
        secs = _parse_duration(raw)
        if secs is not None and secs > 0:
            return min(75.0, max(1.0, secs + 1.0))
    return fallback


_BODY_RETRY_DELAY = re.compile(r'"retryDelay"\s*:\s*"([^"]+)"')


def _body_retry_delay(body):
    """Gemini puts its wait in the error body ("retryDelay": "37s"), not a header."""
    match = _BODY_RETRY_DELAY.search(body or "")
    secs = _parse_duration(match.group(1)) if match else None
    return min(75.0, max(1.0, secs + 1.0)) if secs else None


# Order matters: 'ms' must be tried before 'm', or "185ms" reads as 185 MINUTES.
_DURATION_UNITS = (("ms", 0.001), ("h", 3600.0), ("m", 60.0), ("s", 1.0))
_DURATION_TOKEN = re.compile(r"(\d+(?:\.\d+)?)\s*(ms|h|m|s)", re.I)


def _parse_duration(raw):
    """Seconds from a Retry-After value, or None if it is not a duration.

    Two formats show up in practice and they must not be confused. HTTP's own
    Retry-After is a bare integer count of seconds ("60"), while Groq reports
    Go-style compound durations in its rate-limit headers — "2m52.8s", "6s", and
    very commonly sub-second values like "185ms". Reading those milliseconds as
    minutes is a 60000x error in the direction that hurts."""
    try:
        return float(raw)          # bare seconds, per the HTTP spec
    except (TypeError, ValueError):
        pass
    total, matched = 0.0, False
    for value, unit in _DURATION_TOKEN.findall(str(raw)):
        for name, mult in _DURATION_UNITS:
            if unit.lower() == name:
                total += float(value) * mult
                matched = True
                break
    return total if matched else None


# Groq ids that are not chat models, kept out of auto-discovered fallbacks.
_GROQ_NOT_CHAT = ("whisper", "guard", "orpheus", "tts", "allam", "playai", "compound")


def _groq_candidates(requested, client, log):
    """The requested models (retired ids mapped forward), then the defaults, pruned to
    what this key can actually call. If none of them exist any more, every chat model
    Groq lists stands in, so a retirement upstream cannot empty the chain."""
    wanted = []
    for model in list(requested or []) + DEFAULT_GROQ_MODELS:
        model = RETIRED_MODELS.get(model, model)
        if model and model not in wanted:
            wanted.append(model)
    if "groq" not in _LIVE:
        try:
            _LIVE["groq"] = {m.id for m in client.models.list().data}
        except Exception as e:
            _say(log, f"    [chat] groq model list unavailable ({e}) — using configured models")
            _LIVE["groq"] = None
    live = _LIVE["groq"]
    if not live:
        return wanted
    present = [m for m in wanted if m in live]
    if present:
        return present
    _say(log, "    [chat] none of the configured Groq models exist — using Groq's current list")
    return sorted(m for m in live if not any(tag in m.lower() for tag in _GROQ_NOT_CHAT))


def _groq_chat(prompt, temperature, json_mode, models, log):
    """Groq, trying each available model. Returns text or None."""
    api_key = (os.environ.get("GROQ_API_KEY") or "").strip()
    if not api_key:
        return None
    try:
        from groq import Groq
    except Exception as e:
        _say(log, f"    [chat] groq sdk unavailable: {e}")
        return None

    # max_retries=0: the SDK's own silent retries would sleep on a busy model that the
    # cooldown logic below would rather skip.
    client = Groq(api_key=api_key, max_retries=0)
    kwargs = {"messages": [{"role": "user", "content": prompt}], "temperature": temperature}
    if json_mode:
        kwargs["response_format"] = {"type": "json_object"}

    attempts = max(1, int(_env_float("GROQ_MAX_ATTEMPTS", 3)))
    short_wait = _env_float("CHAT_SHORT_WAIT", 8)
    for model in _groq_candidates(models, client, log):
        if not _usable("groq", model):
            continue
        for attempt in range(1, attempts + 1):
            try:
                resp = client.chat.completions.create(model=model, **kwargs)
                text = _clean(resp.choices[0].message.content)
                if text:
                    joblog.ai("chat", "groq", model, ok=True)
                    _recovered("groq", model)
                    return text
                _say(log, f"    [chat] groq {model} returned no text")
                joblog.ai("chat", "groq", model, ok=False, detail="empty answer")
                break
            except Exception as e:
                status = getattr(e, "status_code", None)
                if status == 404:
                    _mark_dead("groq", model, log)
                    break
                if status in _AUTH_ERRORS:
                    _say(log, f"    [chat] groq rejected the key (HTTP {status}) — check GROQ_API_KEY")
                    joblog.ai("chat", "groq", model, ok=False, detail=f"HTTP {status} key rejected")
                    return None
                if status in (400, 413):
                    # Bad request, invalid JSON from the model, or a prompt bigger than the
                    # free tier's per-minute budget: a retry won't help, another model may.
                    _say(log, f"    [chat] groq {model}: HTTP {status}: {str(e)[:200]}")
                    joblog.ai("chat", "groq", model, ok=False, detail=f"HTTP {status}")
                    break
                wait = _retry_after_seconds(e, None)
                pause = wait if wait is not None else 2.0 * attempt
                if attempt < attempts and pause <= short_wait:
                    _say(log, f"    [chat] groq {model} attempt {attempt} "
                              f"{'rate-limited' if status == 429 else 'failed'} — waiting {pause:.0f}s")
                    time.sleep(pause)
                    continue
                why = f"busy (HTTP {status})" if status else f"unreachable ({type(e).__name__})"
                _cool_down("groq", model, _rest_for(status, wait, str(e)), log, why)
                break
    return None


# Gemini models tried in order, first one that answers wins. Google retires model
# ids on a rolling basis (gemini-2.0-flash and gemini-2.5-flash are both 404 to new
# keys now), which is exactly why this is a LIST and not a constant. The `-latest`
# alias sits in the middle as the always-valid safety net. The newest Flash is often
# the one "experiencing high demand" (503), so older ones follow as extra rungs.
DEFAULT_GEMINI_MODELS = ["gemini-3.7-flash", "gemini-flash-latest", "gemini-3.6-flash",
                         "gemini-3.5-flash"]

_GEMINI_ENDPOINT = ("https://generativelanguage.googleapis.com/v1beta/models"
                    "/{model}:generateContent")


def _gemini_models(prefer=None):
    """Preferred model first, then the configured one, then the built-in ladder.

    `prefer` is how the UI's "Gemini Pro" choice reaches the wire. The rest of the
    ladder stays behind it, so picking Pro and hitting its tighter quota falls back
    to Flash instead of failing the job."""
    chosen = (os.environ.get("GEMINI_MODEL") or "").strip()
    ordered = ([prefer] if prefer else []) + ([chosen] if chosen else []) + DEFAULT_GEMINI_MODELS
    seen, out = set(), []
    for m in ordered:
        if m and m not in seen:
            seen.add(m)
            out.append(m)
    return out


def _gemini_extract(payload):
    """Pull the answer text out of a generateContent response.

    Gemini's flash models think before they answer, and those reasoning parts come
    back in the SAME parts array flagged `thought: true`. Concatenating everything
    blindly prepends the model's scratchpad to the JSON and breaks json.loads, so
    thought parts are dropped here."""
    candidates = payload.get("candidates") or []
    if not candidates:
        return "", (payload.get("promptFeedback") or {}).get("blockReason") or "no candidates"
    cand = candidates[0]
    parts = (cand.get("content") or {}).get("parts") or []
    text = "".join(p.get("text", "") for p in parts
                   if isinstance(p, dict) and not p.get("thought"))
    return text.strip(), cand.get("finishReason") or ""


def _gemini_chat(prompt, temperature, json_mode, log, prefer_model=None):
    """Google Gemini over plain REST. Returns text or None.

    Deliberately has NO SDK dependency: urllib is in the standard library, so a key
    on its own is genuinely sufficient. Accepts both the legacy 'AIza…' keys and the
    current 'AQ.…' AI Studio format, since the wire protocol is the same for both."""
    api_key = (os.environ.get("GEMINI_API_KEY") or os.environ.get("GOOGLE_API_KEY") or "").strip()
    if not api_key:
        return None
    import urllib.request
    import urllib.error

    cfg = {"temperature": temperature,
           "maxOutputTokens": int(_env_float("GEMINI_MAX_TOKENS", 8192))}
    if json_mode:
        cfg["responseMimeType"] = "application/json"
    data = json.dumps({"contents": [{"role": "user", "parts": [{"text": prompt}]}],
                       "generationConfig": cfg}).encode("utf-8")
    timeout = _env_float("GEMINI_TIMEOUT", 240)
    short_wait = _env_float("CHAT_SHORT_WAIT", 8)

    for model in _gemini_models(prefer_model):
        if not _usable("gemini", model):
            continue
        for attempt in range(1, 3):
            try:
                req = urllib.request.Request(
                    _GEMINI_ENDPOINT.format(model=model), data=data,
                    headers={"x-goog-api-key": api_key, "Content-Type": "application/json"},
                )
                with urllib.request.urlopen(req, timeout=timeout) as resp:
                    payload = json.loads(resp.read().decode("utf-8"))
                text, finish = _gemini_extract(payload)
                text = _clean(text)
                if text:
                    joblog.ai("chat", "gemini", model, ok=True)
                    _recovered("gemini", model)
                    return text
                _say(log, f"    [chat] gemini {model} returned no text (finish={finish})")
                joblog.ai("chat", "gemini", model, ok=False, detail=f"empty (finish={finish})")
                break
            except urllib.error.HTTPError as e:
                body = ""
                try:
                    body = e.read(4096).decode("utf-8", "replace")
                except Exception:
                    pass
                if e.code == 404:
                    _mark_dead("gemini", model, log)
                    break
                if e.code in _AUTH_ERRORS or "API_KEY_INVALID" in body:
                    _say(log, f"    [chat] gemini rejected the key (HTTP {e.code}) — check GEMINI_API_KEY")
                    joblog.ai("chat", "gemini", model, ok=False, detail=f"HTTP {e.code} key rejected")
                    return None
                if e.code == 400:
                    _say(log, f"    [chat] gemini {model}: HTTP 400: {body[:200]}")
                    joblog.ai("chat", "gemini", model, ok=False, detail="HTTP 400")
                    break
                wait = _retry_after_seconds(e, None) or _body_retry_delay(body)
                if attempt < 2 and wait is not None and wait <= short_wait:
                    _say(log, f"    [chat] gemini {model} HTTP {e.code} — waiting {wait:.0f}s")
                    time.sleep(wait)
                    continue
                why = "rate-limited (HTTP 429)" if e.code == 429 else f"busy (HTTP {e.code})"
                _cool_down("gemini", model, _rest_for(e.code, wait, body), log, why)
                break
            except Exception as e:
                # A timeout already cost GEMINI_TIMEOUT seconds; waiting that long again
                # on the same overloaded model is how one call stalled for many minutes.
                # Rest it at once. A dropped connection gets one quick retry first.
                if attempt < 2 and not _is_timeout(e):
                    _say(log, f"    [chat] gemini {model} attempt {attempt} failed: {e}")
                    time.sleep(2)
                    continue
                _cool_down("gemini", model, 60 if _is_timeout(e) else 30, log,
                           "timed out" if _is_timeout(e) else f"unreachable ({type(e).__name__})")
                break
    return None


_OPENROUTER_API = "https://openrouter.ai/api/v1"


def _openrouter_candidates(log):
    """OPENROUTER_MODEL, then OPENROUTER_FALLBACK_MODELS (or the defaults), pruned to
    ids OpenRouter still lists. If none survive, the free text models with the largest
    context stand in. The model list is public, so this needs no key."""
    import urllib.request
    configured = []
    raw = ",".join([os.environ.get("OPENROUTER_MODEL") or "",
                    os.environ.get("OPENROUTER_FALLBACK_MODELS") or ",".join(DEFAULT_OPENROUTER_MODELS)])
    for model in raw.split(","):
        model = model.strip()
        if model and model not in configured:
            configured.append(model)
    if "openrouter" not in _LIVE:
        try:
            with urllib.request.urlopen(f"{_OPENROUTER_API}/models", timeout=15) as resp:
                listed = json.loads(resp.read().decode("utf-8")).get("data") or []
            _LIVE["openrouter"] = {m["id"]: m for m in listed if isinstance(m, dict) and m.get("id")}
        except Exception as e:
            _say(log, f"    [chat] openrouter model list unavailable ({e}) — using configured models")
            _LIVE["openrouter"] = None
    live = _LIVE["openrouter"]
    if not live:
        return configured
    present = [m for m in configured if m in live]
    if present:
        return present

    def text_out(info):
        return "text" in ((info.get("architecture") or {}).get("output_modalities") or ["text"])

    free = [m for m, info in live.items()
            if m.endswith(":free") and (info.get("context_length") or 0) >= 32000 and text_out(info)]
    free.sort(key=lambda m: -(live[m].get("context_length") or 0))
    _say(log, "    [chat] none of the configured OpenRouter models exist — using its free models")
    return free[:4]


def _openrouter_chat(prompt, temperature, json_mode, log):
    """OpenRouter — one key fronts dozens of models, including free ones. Plain HTTP,
    no SDK. Returns text or None."""
    api_key = (os.environ.get("OPENROUTER_API_KEY") or "").strip()
    if not api_key:
        return None
    import urllib.request
    import urllib.error

    short_wait = _env_float("CHAT_SHORT_WAIT", 8)
    for model in _openrouter_candidates(log):
        if not _usable("openrouter", model):
            continue
        body = {"model": model, "temperature": temperature,
                "messages": [{"role": "user", "content": prompt}]}
        if json_mode:
            body["response_format"] = {"type": "json_object"}
        data = json.dumps(body).encode("utf-8")
        for attempt in range(1, 3):
            try:
                req = urllib.request.Request(
                    f"{_OPENROUTER_API}/chat/completions", data=data,
                    headers={"Authorization": f"Bearer {api_key}",
                             "Content-Type": "application/json"},
                )
                with urllib.request.urlopen(req, timeout=120) as resp:
                    parsed = json.loads(resp.read().decode("utf-8"))
                choices = parsed.get("choices") or []
                text = _clean(((choices[0].get("message") or {}).get("content") or "") if choices else "")
                if text:
                    joblog.ai("chat", "openrouter", model, ok=True)
                    _recovered("openrouter", model)
                    return text
                # OpenRouter can answer 200 with an upstream error in the body.
                detail = (parsed.get("error") or {}).get("message") or "empty answer"
                _cool_down("openrouter", model, 30, log, f"no answer ({str(detail)[:80]})")
                break
            except urllib.error.HTTPError as e:
                if e.code == 404:
                    _mark_dead("openrouter", model, log)
                    break
                if e.code in _AUTH_ERRORS:
                    _say(log, f"    [chat] openrouter rejected the key (HTTP {e.code}) — check OPENROUTER_API_KEY")
                    joblog.ai("chat", "openrouter", model, ok=False, detail=f"HTTP {e.code} key rejected")
                    return None
                if e.code in (400, 402):
                    # 400: this model rejects the request; 402: a paid model with no credit.
                    _say(log, f"    [chat] openrouter {model}: HTTP {e.code}")
                    joblog.ai("chat", "openrouter", model, ok=False, detail=f"HTTP {e.code}")
                    break
                wait = _retry_after_seconds(e, None)
                if attempt < 2 and wait is not None and wait <= short_wait:
                    time.sleep(wait)
                    continue
                _cool_down("openrouter", model, _rest_for(e.code, wait), log, f"busy (HTTP {e.code})")
                break
            except Exception as e:
                if attempt < 2:
                    _say(log, f"    [chat] openrouter {model} attempt {attempt} failed: {e}")
                    time.sleep(2)
                    continue
                _cool_down("openrouter", model, 30, log, f"unreachable ({type(e).__name__})")
    return None


DEFAULT_CHAT_ORDER = "gemini,groq,openrouter"

# The default picker is Gemini, not Groq. Selection is the one task in the pipeline
# that has to read a WHOLE transcript, and the two providers are not comparable
# there: Gemini Flash takes a 19-minute Hindi transcript (~12k tokens) in a single
# call, while Groq's free tier allows 8k tokens PER MINUTE across all calls — so the
# same transcript has to be split into many chunks that then throttle each other.
DEFAULT_SELECTION_MODEL = "gemini"


# Models the UI can offer for the selection pass, in the order they are shown.
# key -> (provider, concrete model or None, label, one-line note)
SELECTION_MODELS = [
    ("gemini",            ("gemini", None, "Gemini Flash",
                           "Google. Reads the whole transcript in one pass — the default, "
                           "and the best pick for long videos.")),
    ("gemini-pro",        ("gemini", "gemini-pro-latest", "Gemini Pro",
                           "Google's reasoning model. Slower and on a tighter free quota, "
                           "but the best judge of where a thought actually ends — worth it "
                           "for interviews and podcasts.")),
    ("auto",              (None, None, "Auto",
                           "Try each provider in turn. Never fails while one key works.")),
    ("groq:openai/gpt-oss-120b", ("groq", "openai/gpt-oss-120b", "GPT-OSS 120B",
                           "Groq, free. A strong reasoning model; long videos are split "
                           "into smaller pieces to fit the free per-minute budget.")),
    ("groq:qwen/qwen3.8-27b",    ("groq", "qwen/qwen3.8-27b", "Qwen 3.8 27B",
                           "Groq, free. Faster reasoning model, good second opinion.")),
    ("openrouter",        ("openrouter", None, "OpenRouter",
                           "Optional extra fallback using OpenRouter's free models.")),
]

# Selection keys saved before Groq retired its Llama models.
LEGACY_SELECTION_KEYS = {
    "groq:llama-3.3-70b-versatile": "groq:openai/gpt-oss-120b",
    "groq:llama-3.1-8b-instant": "groq:qwen/qwen3.8-27b",
}


def _selection_entry(key):
    key = (key or "auto").strip()
    return dict(SELECTION_MODELS).get(LEGACY_SELECTION_KEYS.get(key, key))


def selection_model_catalogue():
    """The model list for the UI, each flagged with whether its key is actually set."""
    st = provider_status().get("chat", {})
    out = []
    for key, (prov, model, label, note) in SELECTION_MODELS:
        out.append({
            "key": key, "label": label, "help": note,
            "provider": prov or "auto",
            # Auto always has something to try as long as any one key is set.
            "available": bool(st.get(prov)) if prov else any(st.values()),
            "default": key == DEFAULT_SELECTION_MODEL,
        })
    return out


def _wait_for_recovery(seconds):
    """Sleep in short slices so a cancelled job is not held hostage by a cooldown."""
    end = time.monotonic() + seconds
    while True:
        if CANCEL_CHECK is not None:
            CANCEL_CHECK()
        left = end - time.monotonic()
        if left <= 0:
            return
        time.sleep(min(1.0, left))


def chat(prompt, temperature=0.2, json_mode=False, log=None, groq_models=None,
         prefer_model=None):
    """Run a single-prompt completion through the whole provider chain.

    Order is configurable via env CHAT_ORDER (comma list of
    gemini,groq,openrouter). Returns the raw response text (caller parses
    it), or "" if every provider failed. `json_mode=True` asks for strict JSON,
    and an answer that is not JSON moves on to the next provider.

    `prefer_model` is a key from SELECTION_MODELS. It moves that provider to the
    front (and pins its model) WITHOUT dropping the rest of the chain — a chosen
    model that is rate-limited still falls back rather than failing the job.
    """
    models = list(groq_models or DEFAULT_GROQ_MODELS)
    forced = _selection_entry(prefer_model)
    forced_provider = forced[0] if forced else None
    if forced_provider == "groq" and forced[1]:
        models = [forced[1]] + [m for m in models if m != forced[1]]
    engines = {
        "gemini": lambda: _gemini_chat(prompt, temperature, json_mode, log,
                                       forced[1] if forced_provider == "gemini" else None),
        "groq": lambda: _groq_chat(prompt, temperature, json_mode, models, log),
        "openrouter": lambda: _openrouter_chat(prompt, temperature, json_mode, log),
    }
    order = [o.strip().lower() for o in
             os.environ.get("CHAT_ORDER", DEFAULT_CHAT_ORDER).split(",") if o.strip()]
    order = [o for o in order if o in engines]
    if forced_provider:
        order = [forced_provider] + [o for o in order if o != forced_provider]
        _say(log, f"    [chat] preferred model: {prefer_model}")

    deadline = time.monotonic() + _env_float("CHAT_PATIENCE", 300)
    unparsed = ""          # a non-JSON answer, returned only if nothing better arrives
    waited = False
    while True:
        for i, name in enumerate(order):
            out = engines[name]()
            if not out:
                if i + 1 < len(order):
                    _say(log, f"    [chat] '{name}' unavailable -> trying '{order[i + 1]}'")
                continue
            if json_mode and not _parses_as_json(out):
                _say(log, f"    [chat] '{name}' answered without valid JSON — trying the next provider")
                joblog.ai("chat", name, "", ok=False, detail="answer was not valid JSON")
                unparsed = unparsed or out
                continue
            if i > 0 or waited:
                _say(log, f"    [chat] recovered via provider '{name}'")
            return out
        wait = _next_recovery(order)
        if wait is None or time.monotonic() + wait > deadline:
            break
        _say(log, f"    [chat] every provider is busy — waiting {wait:.0f}s for the first to recover")
        _wait_for_recovery(wait + 0.5)
        waited = True
    if unparsed:
        return unparsed
    _say(log, "    [chat] ALL chat providers failed (returning empty)")
    joblog.ai("chat", "ALL PROVIDERS", "", ok=False, detail="every provider failed")
    return ""


# How much transcript one selection call may carry, per provider, in CHARACTERS.
#
# These are budgets for the FREE tiers, and the spread between them is the whole
# reason long videos used to fail. Hindi tokenises at roughly 0.5 tokens/char, so
# Groq's 8k tokens-per-minute ceiling is only ~16k characters of Hindi per MINUTE,
# shared by every call. Gemini Flash has a million-token context and a far larger
# per-minute allowance, so it swallows a feature-length transcript whole.
CHAT_CHUNK_CHARS = {
    "gemini":     240000,
    "groq":         6000,   # 8k tokens/min, and reasoning tokens count against it
    "openrouter":  24000,
}
DEFAULT_CHUNK_CHARS = 9000


def chunk_chars_for(prefer_model=None):
    """Characters of transcript to put in one selection call for this model choice.

    SELECTION_CHUNK_CHARS overrides everything when set, so a paid tier can be dialled
    in without touching code. "auto" is costed as the FIRST provider in the chain that
    actually has a key — that is the one that will really answer, and sizing chunks for
    a provider that never runs is how a long video ends up split 13 ways for nothing."""
    override = (os.environ.get("SELECTION_CHUNK_CHARS") or "").strip()
    if override:
        try:
            return max(1500, int(override))
        except ValueError:
            pass

    forced = _selection_entry(prefer_model)
    provider = forced[0] if forced else None
    if not provider:
        st = provider_status().get("chat", {})
        order = [o.strip().lower() for o in
                 os.environ.get("CHAT_ORDER", DEFAULT_CHAT_ORDER).split(",") if o.strip()]
        provider = next((p for p in order if st.get(p)), None)
    return CHAT_CHUNK_CHARS.get(provider, DEFAULT_CHUNK_CHARS)


# ─────────────────────────────────────────────────────────────
# TRANSCRIPTION  (Groq Whisper  ->  Deepgram  ->  local faster-whisper)
# Every engine returns the SAME normalised shape:
#   {"segments": [{"start","end","text","words":[{"word","start","end"}]}]}
# ─────────────────────────────────────────────────────────────

_GROQ_WHISPER_MODELS = ("whisper-large-v3", "whisper-large-v3-turbo")


def _audio_seconds(path, log=None):
    """Length of an audio file in seconds via ffprobe, or None."""
    try:
        result = run_cmd(["ffprobe", "-v", "error", "-show_entries", "format=duration",
                          "-of", "default=noprint_wrappers=1:nokey=1", path],
                         timeout=60, retries=1, log=log, label="ffprobe-audio")
        return float((result.stdout or "").strip().splitlines()[0])
    except Exception:
        return None


def _groq_wait(err):
    """Seconds Groq asked us to wait (uncapped, unlike _retry_after_seconds), or None.
    An audio quota can name a wait of many minutes, and that must be seen as such."""
    headers = getattr(getattr(err, "response", None), "headers", None) or {}
    for name in ("retry-after", "x-ratelimit-reset-audio-seconds", "x-ratelimit-reset-requests"):
        try:
            secs = _parse_duration((headers.get(name) or "").strip())
        except Exception:
            secs = None
        if secs:
            return secs
    return None


def _groq_parts(duration, chunk, overlap, min_tail=60.0):
    """(core_start, core_end, cut_start, cut_end) for each part. Cores tile the audio
    with no gaps; cuts add `overlap` on each side so a word at a core edge is heard
    whole by one part. A tail shorter than `min_tail` joins the previous part."""
    starts = [0.0]
    while starts[-1] + chunk < duration:
        starts.append(starts[-1] + chunk)
    if len(starts) > 1 and duration - starts[-1] < min_tail:
        starts.pop()
    parts = []
    for i, core_start in enumerate(starts):
        core_end = starts[i + 1] if i + 1 < len(starts) else duration
        parts.append((core_start, core_end,
                      max(0.0, core_start - overlap), min(duration, core_end + overlap)))
    return parts


def _groq_whisper_once(client, path, language, log, spent):
    """Transcribe one file. Returns (model, segments, words), None when this file
    failed, or "fatal" when the key or request is rejected outright. `spent` collects
    models whose audio quota ran out, so later parts go straight to the other one."""
    with open(path, "rb") as f:
        audio = f.read()
    max_wait = _env_float("GROQ_WHISPER_MAX_WAIT", 90)
    for model in _GROQ_WHISPER_MODELS:
        if model in spent:
            continue
        for attempt in range(1, 4):
            try:
                _say(log, f"  [transcribe] Groq Whisper {model} attempt {attempt}/3")
                tr = client.audio.transcriptions.create(
                    file=(os.path.basename(path), audio), model=model,
                    response_format="verbose_json", language=language,
                    timestamp_granularities=["word", "segment"])
                data = json.loads(tr.model_dump_json())
                segs, words = data.get("segments") or [], data.get("words") or []
                if words and segs and "words" not in segs[0]:
                    # Word timestamps arrive at the root; hang each on its segment.
                    for s in segs:
                        s["words"] = []
                    for w in words:
                        for s in segs:
                            if s["start"] <= w["start"] <= s["end"]:
                                s["words"].append(w)
                                break
                if segs:
                    return model, segs, words
                _say(log, f"  [transcribe] Groq {model} returned no segments")
                break
            except Exception as e:
                status = getattr(e, "status_code", None)
                if status in _NON_RETRYABLE:
                    _say(log, f"  [transcribe] Groq Whisper rejected the request (HTTP {status}): {e}")
                    joblog.ai("transcribe", "groq", model, ok=False, detail=f"HTTP {status}")
                    return "fatal"
                if status == 413:
                    _say(log, f"  [transcribe] Groq {model}: file too large (HTTP 413)")
                    break
                if status == 429:
                    wait = _groq_wait(e)
                    if attempt < 3 and wait is not None and wait <= max_wait:
                        _say(log, f"  [transcribe] Groq {model} rate-limited — waiting {wait:.0f}s")
                        time.sleep(wait)
                        continue
                    spent.add(model)
                    _say(log, f"  [transcribe] Groq {model} audio quota used up for now"
                              + (f" (resets in {wait / 60:.0f} min)" if wait else "")
                              + " — switching model")
                    joblog.ai("transcribe", "groq", model, ok=False, detail="audio quota used up")
                    break
                if attempt < 3:
                    _say(log, f"  [transcribe] Groq {model} error (attempt {attempt}): {e} — retry in {2 ** attempt}s")
                    time.sleep(2 ** attempt)
                    continue
                break
    return None


def _groq_whisper_transcribe(audio_path, language, log):
    """Groq Whisper, splitting long audio into overlapping parts.

    Groq rejects uploads over its size cap (25 MB on the free tier, about 1h45m of
    the 32 kbps speech mp3), which made it useless as the fallback for long streams.
    Audio longer than GROQ_WHISPER_CHUNK_SECONDS (or over the cap) is cut into
    parts, each transcribed on its own, then shifted back to source time and
    stitched. A segment is kept only from the part whose core window it starts in,
    so the overlap never duplicates or truncates words at a join."""
    api_key = (os.environ.get("GROQ_API_KEY") or "").strip()
    if not api_key:
        return None
    try:
        from groq import Groq
    except Exception:
        return None
    # max_retries=0: these loops own the retries; the SDK's own would multiply them.
    client = Groq(api_key=api_key, max_retries=0)
    spent = set()

    chunk = max(120.0, _env_float("GROQ_WHISPER_CHUNK_SECONDS", 1200))
    overlap = _env_float("GROQ_WHISPER_OVERLAP_SECONDS", 3)
    limit_mb = _env_float("GROQ_WHISPER_MAX_MB", 25)
    size_mb = os.path.getsize(audio_path) / (1024 * 1024)
    duration = _audio_seconds(audio_path, log)

    if size_mb <= limit_mb and (duration is None or duration <= chunk + 60):
        got = _groq_whisper_once(client, audio_path, language, log, spent)
        if not got or got == "fatal":
            return None
        model, segs, words = got
        joblog.ai("transcribe", "groq", model, ok=True, detail=f"{len(segs)} segments")
        return {"segments": segs, "words": words, "_engine": f"groq:{model}"}

    if duration is None:
        _say(log, f"  [transcribe] Groq Whisper skipped: audio is {size_mb:.0f} MB and its "
                  "length could not be measured to split it")
        return None

    parts = _groq_parts(duration, chunk, overlap)
    _say(log, f"  [transcribe] Groq Whisper: {duration / 60:.0f} min of audio in "
              f"{len(parts)} parts of up to {chunk / 60:.0f} min")
    import tempfile
    import shutil
    workdir = tempfile.mkdtemp(prefix="groq-parts-", dir=os.path.dirname(os.path.abspath(audio_path)))
    segments, all_words, models, missing = [], [], set(), []
    try:
        for i, (core_start, core_end, cut_start, cut_end) in enumerate(parts):
            if CANCEL_CHECK is not None:
                CANCEL_CHECK()
            if len(spent) == len(_GROQ_WHISPER_MODELS):
                missing.extend(range(i, len(parts)))
                break
            part = os.path.join(workdir, f"part_{i:03d}.mp3")
            cut = run_cmd(["ffmpeg", "-y", "-ss", f"{cut_start:.3f}", "-t", f"{cut_end - cut_start:.3f}",
                           "-i", audio_path, "-vn", "-ar", "16000", "-ac", "1", "-b:a", "32k",
                           "-f", "mp3", part], timeout=300, retries=1, log=log, label="ffmpeg-groq-part")
            if cut.returncode != 0 or not os.path.isfile(part):
                _say(log, f"  [transcribe] Groq part {i + 1}/{len(parts)}: could not cut the audio")
                missing.append(i)
                continue
            got = _groq_whisper_once(client, part, language, log, spent)
            try:
                os.remove(part)
            except OSError:
                pass
            if got == "fatal":
                return None
            if not got:
                missing.append(i)
                continue
            model, segs, words = got
            models.add(model)
            shift = lambda w: {**w, "start": w["start"] + cut_start, "end": w["end"] + cut_start}
            for s in segs:
                start = s["start"] + cut_start
                if core_start <= start < core_end:
                    seg = {**s, "start": start, "end": s["end"] + cut_start,
                           "words": [shift(w) for w in s.get("words") or []]}
                    segments.append(seg)
            all_words.extend(shift(w) for w in words if core_start <= w["start"] + cut_start < core_end)
            _say(log, f"  [transcribe] Groq part {i + 1}/{len(parts)} done via {model}")
    finally:
        shutil.rmtree(workdir, ignore_errors=True)

    if not segments:
        return None
    done = len(parts) - len(missing)
    detail = f"{len(segments)} segments, {done}/{len(parts)} parts"
    if missing:
        gaps = ", ".join(f"{parts[i][0] / 60:.0f}-{parts[i][1] / 60:.0f} min" for i in missing)
        _say(log, f"  [transcribe] WARNING: Groq transcript has gaps ({gaps}); clips can only "
                  "come from the transcribed parts")
    joblog.ai("transcribe", "groq", "+".join(sorted(models)), ok=True, detail=detail)
    return {"segments": segments, "words": all_words,
            "_engine": f"groq:{'+'.join(sorted(models))} ({done}/{len(parts)} parts)"}


def _deepgram_transcribe(audio_path, language, log, diarize=False):
    """diarize=True asks Deepgram for speaker labels, which arrive on every word
    and utterance. That is what podcast mode cuts on (a clip should end when the
    guest finishes answering, not mid-way into the next question) and what gives
    the captions a colour per speaker."""
    api_key = os.environ.get("DEEPGRAM_API_KEY")
    if not api_key:
        return None
    try:
        from deepgram import DeepgramClient
    except Exception:
        return None

    with open(audio_path, "rb") as f:
        buf = f.read()

    # nova-3 is the best model but occasionally 500s; nova-2 is the proven fallback.
    for model in ("nova-3", "nova-2"):
        for attempt in range(1, 3):
            try:
                _say(log, f"  [transcribe] Deepgram {model} attempt {attempt}/2")
                # api_key MUST be passed explicitly: deepgram-sdk 7.x dropped the
                # no-arg constructor's env lookup, which silently broke transcription.
                # The SDK's default 60s timeout is shorter than Deepgram takes to
                # answer for a long recording, which failed every attempt.
                client = DeepgramClient(api_key=api_key,
                                        timeout=_env_float("DEEPGRAM_TIMEOUT", 600))
                kw = {}
                if diarize:
                    kw["diarize"] = True
                response = client.listen.v1.media.transcribe_file(
                    request=buf, model=model, language=language,
                    smart_format=True, utterances=True, **kw,
                )
                if hasattr(response, "to_dict"):
                    data = response.to_dict()
                elif hasattr(response, "model_dump"):
                    data = response.model_dump()
                else:
                    data = json.loads(response.json())

                out = {"segments": []}
                for u in data.get("results", {}).get("utterances", []):
                    seg = {"start": u.get("start"), "end": u.get("end"),
                           "text": u.get("transcript"), "words": []}
                    # speaker is absent unless diarize was requested; keeping it
                    # None rather than 0 lets callers tell "one speaker" apart
                    # from "we never asked".
                    if u.get("speaker") is not None:
                        seg["speaker"] = u.get("speaker")
                    for w in u.get("words", []):
                        wd = {"word": w.get("punctuated_word", w.get("word")),
                              "start": w.get("start"), "end": w.get("end")}
                        if w.get("speaker") is not None:
                            wd["speaker"] = w.get("speaker")
                        seg["words"].append(wd)
                    out["segments"].append(seg)
                if out["segments"]:
                    out["_engine"] = f"deepgram:{model}"
                    joblog.ai("transcribe", "deepgram", model, ok=True,
                              detail=f"{len(out['segments'])} segments"
                                     + (" (diarised)" if diarize else ""))
                    return out
                _say(log, f"  [transcribe] Deepgram {model} returned no utterances")
                joblog.ai("transcribe", "deepgram", model, ok=False, detail="no utterances")
                break
            except Exception as e:
                status = getattr(e, "status_code", None)
                if status in _NON_RETRYABLE:
                    _say(log, f"  [transcribe] Deepgram {model}: non-retryable {status}: {e}")
                    joblog.ai("transcribe", "deepgram", model, ok=False, detail=f"HTTP {status}")
                    return None
                _say(log, f"  [transcribe] Deepgram {model} attempt {attempt} failed: {e}")
                time.sleep(2 * attempt)
    return None


def _local_whisper_transcribe(audio_path, language, log):
    """Offline fallback via faster-whisper. Never rate-limits, never 500s — this is
    the bulletproof last resort, ideal on a GPU box (RTX 3050) with CUDA.

    Controlled by env:
      LOCAL_WHISPER_MODEL  (default 'small'; use 'medium'/'large-v3' on a 3050)
      LOCAL_WHISPER_DEVICE (default 'auto' -> cuda if available else cpu)
    """
    try:
        from faster_whisper import WhisperModel
    except Exception:
        _say(log, "  [transcribe] faster-whisper not installed — offline fallback unavailable")
        return None

    model_name = os.environ.get("LOCAL_WHISPER_MODEL", "small")
    device = os.environ.get("LOCAL_WHISPER_DEVICE", "auto")
    compute = os.environ.get("LOCAL_WHISPER_COMPUTE", "")
    try:
        if device == "auto":
            try:
                import torch  # noqa
                device = "cuda" if torch.cuda.is_available() else "cpu"
            except Exception:
                device = "cpu"
        if not compute:
            compute = "float16" if device == "cuda" else "int8"
        _say(log, f"  [transcribe] local faster-whisper model={model_name} device={device} compute={compute}")
        model = WhisperModel(model_name, device=device, compute_type=compute)
        segments_iter, _info = model.transcribe(
            audio_path, language=language, word_timestamps=True,
        )
        out = {"segments": []}
        for seg in segments_iter:
            words = []
            for w in (seg.words or []):
                words.append({"word": w.word.strip(), "start": w.start, "end": w.end})
            out["segments"].append({"start": seg.start, "end": seg.end,
                                    "text": seg.text.strip(), "words": words})
        if out["segments"]:
            out["_engine"] = f"local:{model_name}"
            joblog.ai("transcribe", "local-whisper", model_name, ok=True,
                      detail=f"{len(out['segments'])} segments")
            return out
    except Exception as e:
        _say(log, f"  [transcribe] local whisper failed: {e}")
    return None


def transcribe_audio(audio_path, language="hi", log=None, prefer=None, diarize=False):
    """Word-level transcription with full provider fallback.

    Order is configurable via env TRANSCRIBE_ORDER (comma list of
    deepgram,groq,local) or the `prefer` arg. Returns the normalised dict
    {"segments":[...]} of the first engine that succeeds, else None.

    Deepgram leads because this transcript does double duty: it is what the clip
    selector reads AND what the Hindi captions are timed from. nova-3 is markedly
    better than Whisper on Hindi and on code-switched Hindi/English speech, so
    putting it first improves the picks and the subtitles at the same time — and it
    matches what the per-clip caption pass (CLIP_TRANSCRIBE_ORDER) already did.
    """
    order_str = prefer or os.environ.get("TRANSCRIBE_ORDER", "deepgram,groq,local")
    order = [o.strip().lower() for o in order_str.split(",") if o.strip()]
    engines = {
        "groq": _groq_whisper_transcribe,
        "deepgram": _deepgram_transcribe,
        "local": _local_whisper_transcribe,
    }
    for name in order:
        fn = engines.get(name)
        if not fn:
            continue
        # Only Deepgram can label speakers. Podcast mode needs that, so when it is
        # asked for, engines that cannot provide it are skipped rather than silently
        # returning a transcript with no speakers (which would make podcast mode
        # look broken instead of unavailable).
        if diarize:
            if name != "deepgram":
                _say(log, f"  [transcribe] '{name}' cannot label speakers — skipped "
                          f"(podcast mode needs Deepgram)")
                joblog.ai("transcribe", name, "", ok=False, detail="skipped: cannot diarise")
                continue
            data = fn(audio_path, language, log, diarize=True)
        else:
            data = fn(audio_path, language, log)
        if data and data.get("segments"):
            _say(log, f"  [transcribe] SUCCESS via {data.get('_engine', name)} "
                      f"({len(data['segments'])} segments)")
            return data
    _say(log, "  [transcribe] ALL transcription providers failed")
    joblog.ai("transcribe", "ALL ENGINES", "", ok=False, detail="every engine failed")
    return None


# ─────────────────────────────────────────────────────────────
# SUBPROCESS with timeout + retry
# ─────────────────────────────────────────────────────────────

def run_cmd(cmd, timeout=None, retries=1, backoff=3, log=None, label=""):
    """Run an external command with a hard timeout and optional retries.

    A hung ffmpeg/yt-dlp would otherwise block a worker thread forever, so every
    external call in the pipeline goes through here. Returns the final
    CompletedProcess (returncode != 0 on failure); a timeout is reported as
    returncode 124 rather than raising, so callers handle one failure shape.
    """
    label = label or (cmd[0] if cmd else "cmd")
    last = None
    for attempt in range(1, max(1, retries) + 1):
        try:
            last = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
            if last.returncode == 0:
                return last
            _say(log, f"    [{label}] attempt {attempt}/{retries} failed "
                      f"(rc={last.returncode}): {(last.stderr or '').strip()[-200:]}")
        except subprocess.TimeoutExpired:
            _say(log, f"    [{label}] attempt {attempt}/{retries} TIMED OUT after {timeout}s")
            last = subprocess.CompletedProcess(cmd, 124, "", f"timed out after {timeout}s")
        except FileNotFoundError as e:
            # Missing binary — retrying cannot help.
            return subprocess.CompletedProcess(cmd, 127, "", str(e))
        except Exception as e:
            _say(log, f"    [{label}] attempt {attempt}/{retries} errored: {e}")
            last = subprocess.CompletedProcess(cmd, 1, "", str(e))
        if attempt < retries:
            time.sleep(backoff * attempt)
    return last


def run_cmd_streaming(cmd, timeout=None, log=None, label="", on_line=None):
    """Like run_cmd, but hands every stdout line to `on_line` as it arrives.

    run_cmd uses capture_output, which buffers until the process exits — fine for
    ffprobe, useless for a ten-minute download the user is watching. This keeps the
    same CompletedProcess return shape (rc 124 on timeout) so callers do not need a
    second failure path. stderr is folded into stdout because yt-dlp splits progress
    and warnings across both and the caller only wants one stream to scan.
    """
    label = label or (cmd[0] if cmd else "cmd")
    buf = []
    try:
        proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                text=True, bufsize=1)
    except FileNotFoundError as e:
        return subprocess.CompletedProcess(cmd, 127, "", str(e))
    except Exception as e:
        return subprocess.CompletedProcess(cmd, 1, "", str(e))

    deadline = (time.time() + timeout) if timeout else None
    try:
        for line in proc.stdout:
            buf.append(line)
            if on_line:
                try:
                    on_line(line.rstrip("\n"))
                except Exception:
                    pass          # a broken progress callback must not kill the download
            if deadline and time.time() > deadline:
                proc.kill()
                _say(log, f"    [{label}] TIMED OUT after {timeout}s")
                return subprocess.CompletedProcess(cmd, 124, "".join(buf),
                                                   f"timed out after {timeout}s")
        proc.wait(timeout=30)
    except Exception as e:
        try: proc.kill()
        except Exception: pass
        return subprocess.CompletedProcess(cmd, 1, "".join(buf), str(e))

    out = "".join(buf)
    return subprocess.CompletedProcess(cmd, proc.returncode or 0, out,
                                       "" if proc.returncode == 0 else out[-2000:])


def have_binary(name):
    return shutil.which(name) is not None


# ─────────────────────────────────────────────────────────────
# PROVIDER STATUS  (drives the setup screen / provider badges)
# ─────────────────────────────────────────────────────────────

def provider_status():
    """Report which capabilities are actually usable right now.

    Purely local inspection (keys + installed packages + binaries) — no network
    calls, so it is cheap enough for the UI to poll.
    """
    def _key(*names):
        return any((os.environ.get(n) or "").strip() for n in names)

    def _mod(name):
        try:
            __import__(name)
            return True
        except Exception:
            return False

    chat_providers = {
        # Gemini is reached over plain REST, so the key is the ONLY requirement —
        # there is no SDK left to be missing and no second way for this to read
        # False while a working key sits in .env.
        "gemini": _key("GEMINI_API_KEY", "GOOGLE_API_KEY"),
        "groq": _key("GROQ_API_KEY"),
        "openrouter": _key("OPENROUTER_API_KEY"),
    }
    transcribe_providers = {
        "groq": _key("GROQ_API_KEY"),
        "deepgram": _key("DEEPGRAM_API_KEY") and _mod("deepgram"),
        "local": _mod("faster_whisper"),
    }
    return {
        "chat": chat_providers,
        "transcribe": transcribe_providers,
        "chat_ready": any(chat_providers.values()),
        "transcribe_ready": any(transcribe_providers.values()),
        "ffmpeg": have_binary("ffmpeg") and have_binary("ffprobe"),
        "ytdlp": have_binary("yt-dlp"),
    }


# ─────────────────────────────────────────────────────────────
# VIDEO ENCODER SELECTION  (NVENC -> AMF -> QSV -> libx264)
# ─────────────────────────────────────────────────────────────

_ENCODERS_BLOB = None
_ENCODER_OK = {}   # name -> bool, cached result of a real test-encode

# Quality knob shared across encoders (lower = better quality / bigger file).
_CQ = os.environ.get("ENCODE_CQ", "23")

# Each entry: name -> (ffmpeg args, encoder token to look for in `-encoders`)
_ENCODER_TABLE = {
    "nvenc":   (["-c:v", "h264_nvenc", "-preset", "p4", "-rc", "vbr", "-cq", _CQ, "-b:v", "0"], "h264_nvenc"),
    "amf":     (["-c:v", "h264_amf", "-quality", "balanced", "-rc", "cqp",
                 "-qp_i", _CQ, "-qp_p", _CQ, "-qp_b", _CQ], "h264_amf"),
    "qsv":     (["-c:v", "h264_qsv", "-preset", "faster", "-global_quality", _CQ], "h264_qsv"),
    "cpu":     (["-c:v", "libx264", "-preset", "veryfast", "-crf", _CQ, "-threads", "2"], "libx264"),
}
CPU_ENCODER_ARGS = _ENCODER_TABLE["cpu"][0]

# Auto-detect preference order: GPU encoders first, CPU last (always works).
_AUTO_ORDER = ["nvenc", "amf", "qsv", "cpu"]


def _encoders_blob():
    global _ENCODERS_BLOB
    if _ENCODERS_BLOB is None:
        try:
            r = subprocess.run(["ffmpeg", "-hide_banner", "-encoders"],
                               capture_output=True, text=True)
            _ENCODERS_BLOB = (r.stdout or "") + (r.stderr or "")
        except Exception:
            _ENCODERS_BLOB = ""
    return _ENCODERS_BLOB


def _encoder_works(name, log=None):
    """Truly verify an encoder by doing a 1-frame test-encode.

    `ffmpeg -encoders` only lists what the build was COMPILED with — e.g. a full
    build lists h264_nvenc even on an AMD box with no NVIDIA GPU. The only reliable
    check is to actually run the encoder once. Result is cached per process.
    """
    if name in _ENCODER_OK:
        return _ENCODER_OK[name]
    if name == "cpu":
        _ENCODER_OK[name] = True
        return True
    # Fast reject if the encoder isn't even compiled in.
    if _ENCODER_TABLE[name][1] not in _encoders_blob():
        _ENCODER_OK[name] = False
        return False
    # 256x144 @ 10fps / 2 frames: small enough to be instant, but above the minimum
    # frame size some hardware encoders (notably AMF) require to initialise.
    cmd = (["ffmpeg", "-hide_banner", "-loglevel", "error",
            "-f", "lavfi", "-i", "color=c=black:s=256x144:d=0.2:r=10", "-frames:v", "2"]
           + _ENCODER_TABLE[name][0] + ["-pix_fmt", "yuv420p", "-f", "null", "-"])
    try:
        r = subprocess.run(cmd, capture_output=True, text=True, timeout=30)
        ok = (r.returncode == 0)
        if not ok:
            _say(log, f"   Encoder probe '{name}' unusable on this machine "
                      f"({(r.stderr or '').strip()[-160:]})")
    except Exception as e:
        ok = False
        _say(log, f"   Encoder probe '{name}' errored: {e}")
    _ENCODER_OK[name] = ok
    return ok


def select_video_encoder(log=None, prefer=None):
    """Return (ffmpeg_args, name) for the fastest WORKING H.264 encoder.

    Override with env FFMPEG_ENCODER = auto | nvenc | amf | qsv | cpu (default auto).
    Each GPU candidate is verified with a real test-encode (cached), so on the RTX
    3050 box this resolves to nvenc, and on a box with no usable GPU it cleanly
    falls through to the CPU encoder — which is the guaranteed final fallback.
    """
    choice = (prefer or os.environ.get("FFMPEG_ENCODER", "auto")).strip().lower()

    if choice in _ENCODER_TABLE and choice != "auto":
        if _encoder_works(choice, log):
            _say(log, f"   Video encoder: {choice} (forced)")
            return _ENCODER_TABLE[choice][0], choice
        _say(log, f"   Video encoder: requested '{choice}' not usable -> auto-detecting")

    for name in _AUTO_ORDER:
        if _encoder_works(name, log):
            _say(log, f"   Video encoder: {name} (auto)")
            return _ENCODER_TABLE[name][0], name

    return CPU_ENCODER_ARGS, "cpu"
