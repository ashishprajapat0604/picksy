"""Run the unmodified Piksy Studio pipeline inside the Android application.

The browser talks only to an authenticated loopback ASGI server. Video commands
are dispatched to the APK's FFmpeg libraries through NativeEngine, while the
original provider selection, captions, rendering and publishing code is reused.
"""

import asyncio
import functools
import hmac
import io
import json
import os
from pathlib import Path
import socket
import subprocess
import sys
import tempfile
import threading
import time
from http.cookies import SimpleCookie
from urllib.parse import urlencode
import zipfile

_ORIGINAL_POPEN = subprocess.Popen
_ORIGINAL_RUN = subprocess.run
_native = None
_root = None
_server = None
_server_thread = None
_server_error = None
_configured = False
_jobs_lock = threading.RLock()
_active_jobs = {}
_cancelled_jobs = set()
_processing_requests = 0
_current_job = threading.local()
_gallery_lock = threading.Lock()
_pipeline = None
_render_events = {}


class JobCancelled(BaseException):
    """Cancellation must pass through the pipeline's ordinary retry handlers."""


def _check_cancelled():
    event = getattr(_current_job, "cancel", None)
    if event is not None and event.is_set():
        raise JobCancelled()


def _is_media_command(args):
    return isinstance(args, (list, tuple)) and bool(args) and \
        os.path.basename(str(args[0])) in ("ffmpeg", "ffprobe")


def _execute(args, timeout=None):
    _check_cancelled()
    request = {"args": [str(arg) for arg in args], "timeout": timeout}
    result = json.loads(str(_native.execute(json.dumps(request))))
    _check_cancelled()
    return subprocess.CompletedProcess(args, int(result.get("returncode", 1)),
                                       result.get("stdout") or "", result.get("stderr") or "")


class _DeferredOutput:
    """A captured native session behaves like a readable subprocess pipe."""

    def __init__(self, process, which):
        self.process, self.which, self.stream = process, which, None

    def _get(self):
        if self.stream is None:
            self.process.wait()
            output = self.process._outputs()[self.which]
            self.stream = io.StringIO(output) if self.process.text_mode else io.BytesIO(output)
        return self.stream

    def read(self, *args):
        return self._get().read(*args)

    def readline(self, *args):
        return self._get().readline(*args)

    def __iter__(self):
        return self

    def __next__(self):
        line = self.readline()
        if not line:
            raise StopIteration
        return line

    def close(self):
        if self.stream is not None:
            self.stream.close()


class NativePopen:
    """The subprocess interface used by yt-dlp's FFmpeg post-processors.

    No executable is copied into a writable Android directory. FFmpeg and FFprobe
    execute as native libraries; unrelated commands retain Python's normal Popen.
    """

    def __init__(self, args, *remaining, **kwargs):
        self.args = args
        self._delegate = None
        self._result = None
        self._failure = None
        self._done = threading.Event()
        self._returncode = None
        if not _is_media_command(args):
            self._delegate = _ORIGINAL_POPEN(args, *remaining, **kwargs)
            return
        if remaining or kwargs.get("shell"):
            raise ValueError("Native FFmpeg requires an argument list without shell execution")
        self.text_mode = bool(kwargs.get("text") or kwargs.get("universal_newlines") or
                              kwargs.get("encoding") or kwargs.get("errors"))
        self.encoding = kwargs.get("encoding") or "utf-8"
        self.errors = kwargs.get("errors") or "replace"
        self._stdout_mode = kwargs.get("stdout")
        self._stderr_mode = kwargs.get("stderr")
        self.stdout = _DeferredOutput(self, 0) if self._stdout_mode == subprocess.PIPE else None
        self.stderr = _DeferredOutput(self, 1) if self._stderr_mode == subprocess.PIPE else None
        self.stdin = io.BytesIO() if kwargs.get("stdin") == subprocess.PIPE else None
        self.pid = None
        self._cancel_event = getattr(_current_job, "cancel", None)
        self._thread = threading.Thread(target=self._run, name="Piksy native media", daemon=True)
        self._thread.start()

    def __getattr__(self, name):
        delegate = self.__dict__.get("_delegate")
        if delegate is not None:
            return getattr(delegate, name)
        raise AttributeError(name)

    @property
    def returncode(self):
        return self._delegate.returncode if self._delegate is not None else self._returncode

    @returncode.setter
    def returncode(self, value):
        self._returncode = value

    def _run(self):
        try:
            _current_job.cancel = self._cancel_event
            self._result = _execute(self.args, 86400)
            self._returncode = self._result.returncode
        except BaseException as error:
            self._failure = error
            self._returncode = 255
        finally:
            self._done.set()

    def _outputs(self):
        stdout = self._result.stdout if self._result else ""
        stderr = self._result.stderr if self._result else ""
        if self._stderr_mode == subprocess.STDOUT:
            stdout += stderr
            stderr = ""
        if not self.text_mode:
            stdout, stderr = stdout.encode(self.encoding, self.errors), stderr.encode(self.encoding, self.errors)
        return stdout, stderr

    def poll(self):
        if self._delegate is not None:
            return self._delegate.poll()
        return self._returncode if self._done.is_set() else None

    def wait(self, timeout=None):
        if self._delegate is not None:
            return self._delegate.wait(timeout=timeout)
        if not self._done.wait(timeout):
            raise subprocess.TimeoutExpired(self.args, timeout)
        if self._failure is not None:
            raise self._failure
        return self._returncode

    def communicate(self, input=None, timeout=None):
        if self._delegate is not None:
            return self._delegate.communicate(input=input, timeout=timeout)
        if input:
            raise ValueError("Native FFmpeg input must be a file rather than stdin")
        self.wait(timeout)
        stdout, stderr = self._outputs()
        return (stdout if self._stdout_mode == subprocess.PIPE else None,
                stderr if self._stderr_mode == subprocess.PIPE else None)

    def kill(self):
        if self._delegate is not None:
            return self._delegate.kill()
        _native.cancelNative()

    terminate = kill

    def send_signal(self, _signal):
        self.kill()

    def __enter__(self):
        return self

    def __exit__(self, exc_type, _value, _traceback):
        if self._delegate is not None:
            return self._delegate.__exit__(exc_type, _value, _traceback)
        if exc_type is not None and not self._done.is_set():
            self.kill()
        self.wait()
        for stream in (self.stdout, self.stderr, self.stdin):
            if stream is not None:
                stream.close()
        return False


def _media_run(args, *remaining, **kwargs):
    if not _is_media_command(args):
        return _ORIGINAL_RUN(args, *remaining, **kwargs)
    if remaining or kwargs.get("shell"):
        raise ValueError("Native FFmpeg requires an argument list without shell execution")
    if kwargs.get("input"):
        raise ValueError("Native FFmpeg input must be a file rather than stdin")
    result = _execute(args, kwargs.get("timeout"))
    if result.returncode == 124:
        raise subprocess.TimeoutExpired(args, kwargs.get("timeout"), result.stdout, result.stderr)
    if kwargs.get("stderr") == subprocess.STDOUT:
        result.stdout += result.stderr
        result.stderr = ""
    text = bool(kwargs.get("text") or kwargs.get("encoding") or kwargs.get("universal_newlines"))
    if not text:
        encoding, errors = kwargs.get("encoding") or "utf-8", kwargs.get("errors") or "replace"
        result.stdout = result.stdout.encode(encoding, errors)
        result.stderr = result.stderr.encode(encoding, errors)
    if kwargs.get("check"):
        result.check_returncode()
    return result


def _ytdlp_stream(cmd, timeout=None, log=None, label="", on_line=None):
    """Run the original four download strategies without spawning Python again."""
    from yt_dlp import YoutubeDL, parse_options

    class Logger:
        def debug(self, message):
            if on_line:
                on_line(str(message))
            if log is not None:
                (getattr(log, "log", None) or log)(str(message))

        info = debug
        warning = debug
        error = debug

    args = list(cmd)
    if "-m" in args and "yt_dlp" in args:
        args = args[args.index("yt_dlp") + 1:]
    elif args and os.path.basename(str(args[0])) in ("yt-dlp", "yt_dlp"):
        args = args[1:]
    started = time.monotonic()
    messages = []

    def hook(progress):
        _check_cancelled()
        if timeout and time.monotonic() - started > timeout:
            raise TimeoutError(f"Download timed out after {timeout}s")
        status = progress.get("status")
        if status == "downloading":
            total = progress.get("total_bytes") or progress.get("total_bytes_estimate") or 0
            done = progress.get("downloaded_bytes") or 0
            if total and on_line:
                speed = progress.get("speed") or 0
                eta = progress.get("eta") or 0
                on_line(f"[download] {min(100, 100 * done / total):.1f}% of {total / 1048576:.2f}MiB at "
                        f"{speed / 1048576:.2f}MiB/s ETA {int(eta) // 60:02d}:{int(eta) % 60:02d}")

    # yt-dlp's own parser accepts every flag the desktop downloader passes.
    parsed = parse_options(args)
    options = dict(parsed.ydl_opts)
    options.update(logger=Logger(), progress_hooks=[hook], postprocessor_hooks=[hook],
                   ffmpeg_location="ffmpeg")

    try:
        with YoutubeDL(options) as downloader:
            code = downloader.download(parsed.urls)
        return subprocess.CompletedProcess(cmd, code or 0, "", "")
    except JobCancelled:
        raise
    except Exception as error:
        messages.append(str(error))
        return subprocess.CompletedProcess(cmd, 124 if isinstance(error, TimeoutError) else 1,
                                           "", "\n".join(messages))


def normalize_deepgram(data, model):
    """Keep the desktop transcript schema, including podcast speaker labels."""
    segments = []
    for utterance in data.get("results", {}).get("utterances", []):
        segment = {"start": utterance.get("start"), "end": utterance.get("end"),
                   "text": utterance.get("transcript"), "words": []}
        if utterance.get("speaker") is not None:
            segment["speaker"] = utterance["speaker"]
        for word in utterance.get("words", []):
            item = {"word": word.get("punctuated_word", word.get("word")),
                    "start": word.get("start"), "end": word.get("end")}
            if word.get("speaker") is not None:
                item["speaker"] = word["speaker"]
            segment["words"].append(item)
        segments.append(segment)
    return {"segments": segments, "_engine": f"deepgram:{model}"}


def _deepgram_transcribe(audio_path, language, log, diarize=False):
    import requests
    import providers
    import joblog
    key = (os.environ.get("DEEPGRAM_API_KEY") or "").strip()
    if not key:
        return None
    for model in ("nova-3", "nova-2"):
        query = {"model": model, "language": language, "smart_format": "true", "utterances": "true"}
        if diarize:
            query["diarize_model"] = "latest"
        for attempt in range(1, 3):
            _check_cancelled()
            try:
                providers._say(log, f"  [transcribe] Deepgram {model} attempt {attempt}/2")
                with open(audio_path, "rb") as audio:
                    response = requests.post("https://api.deepgram.com/v1/listen?" + urlencode(query),
                                             headers={"Authorization": f"Token {key}",
                                                      "Content-Type": "application/octet-stream"},
                                             data=audio, timeout=(30, 300))
                _check_cancelled()
                response.raise_for_status()
                result = normalize_deepgram(response.json(), model)
                if result["segments"]:
                    joblog.ai("transcribe", "deepgram", model, ok=True,
                              detail=f"{len(result['segments'])} segments" + (" (diarised)" if diarize else ""))
                    return result
                joblog.ai("transcribe", "deepgram", model, ok=False, detail="no utterances")
                break
            except requests.RequestException as error:
                status = getattr(getattr(error, "response", None), "status_code", None)
                joblog.ai("transcribe", "deepgram", model, ok=False,
                          detail=f"HTTP {status}" if status else "network failure")
                providers._say(log, f"  [transcribe] Deepgram {model} attempt {attempt} failed: {error}")
                if status in providers._NON_RETRYABLE:
                    return None
                time.sleep(2 * attempt)
            except (ValueError, OSError) as error:
                providers._say(log, f"  [transcribe] Deepgram {model} failed: {error}")
                break
    return None


class SessionMiddleware:
    """Require the APK's private session cookie and reject cross-site writes."""

    def __init__(self, app, token, port):
        self.app, self.token = app, token
        self.hosts = {f"127.0.0.1:{port}", f"localhost:{port}"}
        self.origins = {f"http://{host}" for host in self.hosts}

    async def _reject(self, send, detail, status=403):
        body = json.dumps({"detail": detail}).encode()
        await send({"type": "http.response.start", "status": status,
                    "headers": [(b"content-type", b"application/json"),
                                (b"cache-control", b"no-store")]})
        await send({"type": "http.response.body", "body": body})

    async def __call__(self, scope, receive, send):
        global _processing_requests
        if scope["type"] != "http":
            return await self.app(scope, receive, send)
        headers = {key.decode("latin-1").lower(): value.decode("latin-1")
                   for key, value in scope.get("headers", [])}
        cookie = SimpleCookie()
        try:
            cookie.load(headers.get("cookie", ""))
            supplied = cookie.get("piksy_session")
            valid = supplied is not None and hmac.compare_digest(supplied.value, self.token)
        except Exception:
            valid = False
        if not valid or headers.get("host") not in self.hosts:
            return await self._reject(send, "Open Studio from the Piksy application.")
        if scope.get("method") not in ("GET", "HEAD", "OPTIONS"):
            origin = headers.get("origin")
            if (origin and origin not in self.origins) or headers.get("sec-fetch-site") == "cross-site":
                return await self._reject(send, "Cross-site requests are not allowed.")
        path = scope.get("path", "")
        processing = (scope.get("method") == "POST" and
                      (path.startswith("/process/") or path.startswith("/select-clips/")
                       or path.startswith("/burn-subtitles/")))
        if processing:
            try:
                with _jobs_lock:
                    _processing_requests += 1
                    _native.setBusy(True)
            except Exception:
                with _jobs_lock:
                    _processing_requests -= 1
                return await self._reject(send,
                    "Processing could not start. Finish any active Quick editor task, then try again with Studio open.",
                    status=409)
        try:
            return await self.app(scope, receive, send)
        finally:
            if processing:
                try:
                    with _jobs_lock:
                        _processing_requests -= 1
                        _update_busy()
                except Exception as error:
                    print(f"Piksy foreground state update failed: {error}", flush=True)


def _update_busy():
    with _jobs_lock:
        # Queued jobs count as busy: the foreground service has to be running before
        # the worker thread picks a job up, or Android may stop the process in the
        # gap between accepting the request and starting work.
        queued = []
        if _pipeline is not None:
            with _pipeline.JOBS_LOCK:
                queued = [key for key, value in _pipeline.JOBS.items()
                          if value.get("status") == "queued"]
        _native.setBusy(bool(_active_jobs or queued or _processing_requests))


def cancel_all():
    with _jobs_lock:
        queued = set()
        if _pipeline is not None:
            with _pipeline.JOBS_LOCK:
                queued = {key for key, value in _pipeline.JOBS.items()
                          if value.get("status") == "queued"}
        job_ids = list(dict.fromkeys([*_active_jobs, *sorted(queued)]))
        _cancelled_jobs.update(queued)
        for event in _active_jobs.values():
            event.set()
    _native.cancelNative()
    return {"requested": len(job_ids), "jobs": job_ids,
            "message": "Stopping local processing. An active AI request may finish before cancellation."}


def cancel_jobs():
    """JNI entry point used by the native foreground notification and Library."""
    return cancel_all()


def _worker(original):
    @functools.wraps(original)
    def run(job_id, *args, **kwargs):
        nested = getattr(_current_job, "job_id", None) == job_id
        if nested:
            _check_cancelled()
            return original(job_id, *args, **kwargs)
        event = threading.Event()
        with _jobs_lock:
            if job_id in _cancelled_jobs:
                event.set()
                _cancelled_jobs.discard(job_id)
            _active_jobs[job_id] = event
        _current_job.job_id, _current_job.cancel = job_id, event
        try:
            _update_busy()
            _check_cancelled()
            return original(job_id, *args, **kwargs)
        except JobCancelled:
            _pipeline._mobile_original_set_job(job_id, status="cancelled", stage="cancelled",
                                               message="Cancelled on this phone. Finished clips are still available.")
        except Exception as error:
            _pipeline._mobile_original_set_job(job_id, status="failed",
                                               message="Processing could not start. Keep Studio open and try again.")
            print(f"Piksy worker failed: {error}", flush=True)
        finally:
            with _jobs_lock:
                _active_jobs.pop(job_id, None)
                _cancelled_jobs.discard(job_id)
            _current_job.job_id, _current_job.cancel = None, None
            try:
                _update_busy()
            except Exception as error:
                print(f"Piksy foreground cleanup failed: {error}", flush=True)
    return run


def _publish(path):
    path = os.path.realpath(path)
    with _gallery_lock:
        index = os.path.join(_root, "output", "_gallery.json")
        try:
            saved = json.loads(Path(index).read_text())
        except (OSError, ValueError):
            saved = {}
        if path in saved:
            return saved[path]
        uri = str(_native.publishVideo(path) or "")
        if uri:
            saved[path] = uri
            temporary = index + ".tmp"
            Path(temporary).write_text(json.dumps(saved), encoding="utf-8")
            os.replace(temporary, index)
        return uri


def _install_pipeline(root):
    global _pipeline
    # Import after replacing subprocess: yt-dlp subclasses Popen at import time.
    subprocess.Popen, subprocess.run = NativePopen, _media_run
    import providers
    import app as pipeline
    import burn_subtitles

    _pipeline = pipeline
    pipeline._read_env_file = lambda: json.loads(str(_native.keysRead()))

    def write_keys(values):
        existing = pipeline._read_env_file()
        existing.update({key: str(value) for key, value in values.items()
                         if key in pipeline._MANAGED_KEY_NAMES})
        _native.keysWrite(json.dumps(existing))

    pipeline._write_env_file = write_keys
    original_binary = providers.have_binary
    providers.have_binary = lambda name: name in ("ffmpeg", "ffprobe") or (
        name == "yt-dlp" and __import__("importlib.util", fromlist=["find_spec"]).find_spec("yt_dlp") is not None
    ) or original_binary(name)
    providers._deepgram_transcribe = _deepgram_transcribe
    # providers.py maps retired Groq models forward itself; here a cancelled job just
    # has to stop between calls, and while the chain waits out a busy provider.
    providers.CANCEL_CHECK = _check_cancelled
    # Gemini Nano (AICore) describes each clip's frames for the publish kit.
    import clip_vision

    def describe_frames(path, prompt):
        _check_cancelled()
        result = json.loads(str(_native.visionDescribe(path, prompt, 60)))
        _check_cancelled()
        return result

    clip_vision.DESCRIBER = describe_frames
    clip_vision.STATUS = lambda: str(_native.visionStatus())
    original_groq = providers._groq_chat

    def groq_chat(prompt, temperature, json_mode, models, log):
        _check_cancelled()
        result = original_groq(prompt, temperature, json_mode, models, log)
        _check_cancelled()
        return result

    providers._groq_chat = groq_chat
    status_original = providers.provider_status

    def status():
        value = status_original()
        value["transcribe"]["deepgram"] = bool((os.environ.get("DEEPGRAM_API_KEY") or "").strip())
        value["transcribe_ready"] = any(value["transcribe"].values())
        return value

    providers.provider_status = status
    original_streaming = providers.run_cmd_streaming

    def stream(cmd, **kwargs):
        return (_ytdlp_stream(cmd, **kwargs) if (cmd and (
            os.path.basename(str(cmd[0])) in ("yt-dlp", "yt_dlp") or "yt_dlp" in cmd))
            else original_streaming(cmd, **kwargs))

    providers.run_cmd_streaming = stream
    # Phones have none of the desktop GPU encoders; probing for them only costs time.
    providers._AUTO_ORDER = ["cpu"]
    # yt-dlp's post-processors find FFmpeg through NativePopen, not a binary on disk.
    try:
        from yt_dlp.postprocessor.ffmpeg import FFmpegPostProcessor
        FFmpegPostProcessor._determine_executables = lambda self: {"ffmpeg": "ffmpeg", "ffprobe": "ffprobe"}
    except ImportError:
        pass

    original_burn = burn_subtitles.execute_subtitle_workflow
    original_clip = burn_subtitles.burn_subtitles_for_clip

    @functools.wraps(original_clip)
    def render_clip(*args, **kwargs):
        job_dir = kwargs.get("job_dir") or (args[2] if len(args) > 2 else None)
        with _jobs_lock:
            event = _render_events.get(os.path.realpath(job_dir)) if job_dir else None
        previous = getattr(_current_job, "cancel", None)
        _current_job.cancel = event
        try:
            _check_cancelled()
            return original_clip(*args, **kwargs)
        finally:
            _current_job.cancel = previous

    burn_subtitles.burn_subtitles_for_clip = render_clip

    @functools.wraps(original_burn)
    def burn(*args, **kwargs):
        callback = kwargs.get("clip_callback")
        job_dir = kwargs.get("job_dir") or (args[0] if args else None)

        def completed(output_path, reason):
            _check_cancelled()
            if callback:
                callback(output_path, reason)
            try:
                _publish(output_path)
            except Exception as error:
                # A clip that rendered but could not reach the gallery stays in Studio.
                print(f"Piksy gallery save failed: {error}", flush=True)

        kwargs["clip_callback"] = completed
        with _jobs_lock:
            _render_events[os.path.realpath(job_dir)] = getattr(_current_job, "cancel", None)
        try:
            return original_burn(*args, **kwargs)
        finally:
            with _jobs_lock:
                _render_events.pop(os.path.realpath(job_dir), None)

    burn_subtitles.execute_subtitle_workflow = burn
    pipeline._mobile_original_set_job = pipeline._set_job

    def set_job(job_id, **kwargs):
        _check_cancelled()
        return pipeline._mobile_original_set_job(job_id, **kwargs)

    pipeline._set_job = set_job
    for name in ("_run_selection", "_run_subtitles", "_run_full_pipeline"):
        setattr(pipeline, name, _worker(getattr(pipeline, name)))
    _install_routes(pipeline, root)
    return pipeline.app


def _install_routes(pipeline, root):
    from fastapi import File, HTTPException, UploadFile
    from fastapi.responses import FileResponse
    from starlette.background import BackgroundTask

    @pipeline.app.get("/mobile/{filename}", include_in_schema=False)
    def mobile_asset(filename: str):
        if filename not in ("mobile.css", "mobile.js"):
            raise HTTPException(404, "Asset not found")
        return FileResponse(os.path.join(root, "mobile-ui", filename))

    @pipeline.app.get("/api/mobile/info")
    def mobile_info():
        info = json.loads(str(_native.engineInfo()))
        with _jobs_lock:
            info["active_jobs"] = list(_active_jobs)
        info["cookies_imported"] = os.path.isfile(os.path.join(root, "cookies.txt"))
        info["on_device"] = True
        info["beta"] = True
        return info

    @pipeline.app.get("/api/mobile/notices")
    def notices():
        path = os.path.join(root, "THIRD_PARTY_NOTICES.txt")
        if not os.path.isfile(path):
            raise HTTPException(404, "License notices are unavailable in this build.")
        return FileResponse(path, media_type="text/plain; charset=utf-8")

    @pipeline.app.post("/api/mobile/cookies")
    def import_cookies(file: UploadFile = File(...)):
        contents = file.file.read(1_048_577)
        if len(contents) > 1_048_576:
            raise HTTPException(413, "Cookie file must be under 1 MB.")
        try:
            text = contents.decode("utf-8-sig")
        except UnicodeError:
            raise HTTPException(400, "Choose a Netscape cookies.txt text file.")
        entries = [line for line in text.splitlines()
                   if line and (not line.startswith("#") or line.startswith("#HttpOnly_"))]
        if not entries or any(len(line.split("\t")) != 7 for line in entries):
            raise HTTPException(400, "Choose a Netscape cookies.txt export containing browser cookies.")
        destination = os.path.join(root, "cookies.txt")
        Path(destination + ".tmp").write_text(text, encoding="utf-8")
        os.chmod(destination + ".tmp", 0o600)
        os.replace(destination + ".tmp", destination)
        return {"imported": True, "entries": len(entries)}

    @pipeline.app.delete("/api/mobile/cookies")
    def clear_cookies():
        Path(root, "cookies.txt").unlink(missing_ok=True)
        return {"imported": False}

    @pipeline.app.post("/api/mobile/cancel")
    def cancel():
        return cancel_all()

    @pipeline.app.get("/api/mobile/jobs")
    def mobile_jobs():
        with pipeline.JOBS_LOCK:
            return {"jobs": [{"job_id": key, "status": value.get("status"),
                              "message": value.get("message", ""),
                              "clips": len(value.get("final_clips") or value.get("ready_clips") or []),
                              "stage": value.get("stage", "")}
                             for key, value in reversed(list(pipeline.JOBS.items()))]}

    def disk_zip(job_id: str):
        job = pipeline._get_job(job_id)
        if not job:
            raise HTTPException(404, "Job not found")
        clips = job.get("final_clips")
        if not clips:
            raise HTTPException(400, "Subtitled clips not ready yet")
        archive_fd, archive_path = tempfile.mkstemp(prefix="piksy-clips-", suffix=".zip",
                                                    dir=os.path.join(root, "output"))
        os.close(archive_fd)
        try:
            added = 0
            with zipfile.ZipFile(archive_path, "w", zipfile.ZIP_STORED, allowZip64=True) as archive:
                for clip in clips:
                    if os.path.isfile(clip):
                        archive.write(clip, os.path.basename(clip))
                        added += 1
                        sheet = os.path.splitext(clip)[0] + "_POST.txt"
                        if os.path.isfile(sheet):
                            archive.write(sheet, os.path.basename(sheet))
            if not added:
                raise HTTPException(404, "No clip files found on disk")
            return FileResponse(archive_path, media_type="application/zip", filename=f"{job_id}_clips.zip",
                                background=BackgroundTask(os.remove, archive_path))
        except BaseException:
            Path(archive_path).unlink(missing_ok=True)
            raise

    for route in pipeline.app.routes:
        if getattr(route, "path", None) == "/jobs/{job_id}/clips.zip":
            route.endpoint = disk_zip
            route.dependant.call = disk_zip


def start(root, token, port=0):
    """Start one private runtime, returning its actual loopback TCP port."""
    global _native, _root, _server, _server_thread, _server_error, _configured
    if _server_thread is not None and _server_thread.is_alive():
        return _server.config.port
    if not token or len(str(token)) < 32:
        raise ValueError("Studio session token must contain at least 32 characters")
    from java import jclass
    _native = jclass("com.piksy.app.NativeEngine")
    _root = os.path.realpath(root)
    sys.path.insert(0, _root)
    os.chdir(_root)
    os.environ["PYSI_ANDROID"] = "1"
    # One render at a time: a phone has far less memory and thermal headroom than
    # the desktop the pipeline's parallel rendering was tuned for.
    os.environ.setdefault("MAX_RENDER_WORKERS", "1")
    for key, value in json.loads(str(_native.keysRead())).items():
        if key in ("GEMINI_API_KEY", "DEEPGRAM_API_KEY", "GROQ_API_KEY", "OPENROUTER_API_KEY"):
            os.environ[key] = str(value)
    if _configured:
        app = _pipeline.app
    else:
        app = _install_pipeline(_root)
        _configured = True
    import uvicorn
    listener = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    listener.bind(("127.0.0.1", int(port)))
    listener.listen(128)
    actual_port = listener.getsockname()[1]
    authenticated = SessionMiddleware(app, str(token), actual_port)
    config = uvicorn.Config(authenticated, host="127.0.0.1", port=actual_port,
                            loop="asyncio", http="h11", ws="none", lifespan="off",
                            access_log=False, log_config=None, proxy_headers=False,
                            server_header=False, date_header=False)
    _server = uvicorn.Server(config)
    _server_error = None

    def serve():
        global _server_error
        try:
            asyncio.run(_server.serve(sockets=[listener]))
        except BaseException as error:
            _server_error = error
        finally:
            listener.close()

    _server_thread = threading.Thread(target=serve, name="Piksy local Studio", daemon=True)
    _server_thread.start()
    deadline = time.monotonic() + 30
    while not _server.started:
        if _server_error is not None:
            raise RuntimeError("Studio could not start") from _server_error
        if not _server_thread.is_alive() or time.monotonic() > deadline:
            raise RuntimeError("Studio startup timed out")
        time.sleep(0.025)
    return actual_port


def stop():
    if _server is not None:
        cancel_all()
        _server.should_exit = True
