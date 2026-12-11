#!/usr/bin/env python3
"""Boundary tests for the Android runtime glue (mobile_runtime.py), without a device.

A fake NativeEngine stands in for the Java bridge. Tests that need optional packages
(requests, providers) skip when those are missing, so CI can run this before any
dependency is installed.
"""
import asyncio
import importlib.util
import io
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import threading
import types
import unittest
from unittest import mock

PROJECT = Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location("mobile_runtime", PROJECT / "android/app/src/main/python/mobile_runtime.py")
runtime = importlib.util.module_from_spec(spec)
spec.loader.exec_module(runtime)


class FakeNative:
    """Records what the runtime asks of the Java side."""

    def __init__(self):
        self.commands, self.busy, self.cancelled, self.published = [], [], 0, []
        self.reply = {"returncode": 0, "stdout": "out\n", "stderr": "err\n"}
        self.fail_busy = False

    def execute(self, request):
        self.commands.append(json.loads(request))
        return json.dumps(self.reply)

    def setBusy(self, busy):
        if busy and self.fail_busy:
            raise RuntimeError("Quick editor is exporting")
        self.busy.append(bool(busy))

    def cancelNative(self):
        self.cancelled += 1

    def publishVideo(self, path):
        self.published.append(path)
        return f"content://media/{len(self.published)}"


class RuntimeTest(unittest.TestCase):
    def setUp(self):
        self.native = FakeNative()
        runtime._native = self.native
        runtime._active_jobs.clear()
        runtime._cancelled_jobs.clear()
        runtime._current_job.__dict__.clear()
        runtime._pipeline = None

    # ── Native media commands ─────────────────────────────────────────────
    def test_execute_sends_every_argument_as_a_string(self):
        result = runtime._execute(["ffmpeg", "-ss", 1.5, "-i", Path("/x y.mp4")], timeout=30)
        self.assertEqual(self.native.commands[0], {"args": ["ffmpeg", "-ss", "1.5", "-i", "/x y.mp4"], "timeout": 30})
        self.assertEqual((result.returncode, result.stdout, result.stderr), (0, "out\n", "err\n"))

    def test_only_ffmpeg_and_ffprobe_go_native(self):
        self.assertTrue(runtime._is_media_command(["/usr/bin/ffprobe", "-v"]))
        self.assertFalse(runtime._is_media_command(["yt-dlp"]))
        self.assertFalse(runtime._is_media_command("ffmpeg -i x"))
        self.assertFalse(runtime._is_media_command([]))

    def test_media_run_matches_subprocess_run(self):
        result = runtime._media_run(["ffmpeg", "-version"], capture_output=True)
        self.assertEqual(result.stdout, b"out\n")                        # bytes unless text=True
        merged = runtime._media_run(["ffmpeg"], text=True, stderr=subprocess.STDOUT)
        self.assertEqual((merged.stdout, merged.stderr), ("out\nerr\n", ""))
        self.native.reply = {"returncode": 124, "stdout": "", "stderr": "slow"}
        with self.assertRaises(subprocess.TimeoutExpired):
            runtime._media_run(["ffmpeg"], timeout=5)
        self.native.reply = {"returncode": 1, "stdout": "", "stderr": "bad"}
        with self.assertRaises(subprocess.CalledProcessError):
            runtime._media_run(["ffmpeg"], check=True)

    def test_media_run_refuses_shell_and_stdin(self):
        with self.assertRaises(ValueError):
            runtime._media_run(["ffmpeg"], shell=True)
        with self.assertRaises(ValueError):
            runtime._media_run(["ffmpeg"], input=b"data")

    def test_native_popen_behaves_like_a_pipe(self):
        process = runtime.NativePopen(["ffmpeg", "-i", "x"], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
        self.assertEqual(list(process.stdout), ["out\n", "err\n"])
        self.assertEqual(process.wait(), 0)
        self.assertEqual(process.returncode, 0)
        with runtime.NativePopen(["ffprobe"], stdout=subprocess.PIPE, stderr=subprocess.PIPE) as probe:
            self.assertEqual(probe.communicate(), (b"out\n", b"err\n"))

    def test_native_popen_delegates_other_programs(self):
        process = runtime.NativePopen([sys.executable, "-c", "print('hello')"], stdout=subprocess.PIPE, text=True)
        self.assertEqual(process.communicate()[0].strip(), "hello")
        self.assertEqual(self.native.commands, [])

    def test_native_failure_surfaces_on_wait(self):
        self.native.execute = mock.Mock(side_effect=RuntimeError("bridge down"))
        process = runtime.NativePopen(["ffmpeg"])
        with self.assertRaises(RuntimeError):
            process.wait(5)
        self.assertEqual(process.returncode, 255)

    # ── Cancellation ──────────────────────────────────────────────────────
    def test_cancel_check_raises_for_a_cancelled_job(self):
        runtime._current_job.cancel = threading.Event()
        runtime._check_cancelled()
        runtime._current_job.cancel.set()
        with self.assertRaises(runtime.JobCancelled):
            runtime._check_cancelled()
        with self.assertRaises(runtime.JobCancelled):
            runtime._execute(["ffmpeg"])

    def test_cancel_all_stops_running_and_queued_jobs(self):
        running = threading.Event()
        runtime._active_jobs["a"] = running
        runtime._pipeline = types.SimpleNamespace(JOBS_LOCK=threading.Lock(),
                                                  JOBS={"a": {"status": "running"}, "b": {"status": "queued"}})
        answer = runtime.cancel_all()
        self.assertTrue(running.is_set())
        self.assertEqual(answer["jobs"], ["a", "b"])
        self.assertIn("b", runtime._cancelled_jobs)
        self.assertEqual(self.native.cancelled, 1)

    def _pipeline_with(self, original):
        calls = []
        runtime._pipeline = types.SimpleNamespace(JOBS_LOCK=threading.Lock(), JOBS={},
                                                  _mobile_original_set_job=lambda job, **kw: calls.append((job, kw)))
        return runtime._worker(original), calls

    def test_worker_marks_a_job_cancelled_before_it_starts(self):
        run, calls = self._pipeline_with(lambda job: self.fail("must not run"))
        runtime._cancelled_jobs.add("j1")
        run("j1")
        self.assertEqual(calls[0][1]["status"], "cancelled")
        self.assertEqual(runtime._active_jobs, {})
        self.assertEqual(self.native.busy[-1], False)

    def test_worker_start_failure_marks_job_failed_and_releases_service(self):
        def broken(job):
            raise OSError("disk full")
        run, calls = self._pipeline_with(broken)
        run("j2")
        self.assertEqual(calls[0][1]["status"], "failed")
        self.assertEqual(self.native.busy, [True, False])

    def test_worker_passes_through_nested_calls(self):
        seen = []
        run, _ = self._pipeline_with(lambda job, *a: seen.append((job, a)) or "ok")
        runtime._current_job.job_id = "j3"
        self.assertEqual(run("j3", 1), "ok")
        self.assertEqual(self.native.busy, [])

    # ── Loopback authentication ───────────────────────────────────────────
    def _call(self, middleware, method="GET", path="/health", cookie="piksy_session=" + "t" * 32,
              host="127.0.0.1:5000", origin=None):
        headers = [(b"host", host.encode())]
        if cookie:
            headers.append((b"cookie", cookie.encode()))
        if origin:
            headers.append((b"origin", origin.encode()))
        sent = []

        async def send(message):
            sent.append(message)
        asyncio.run(middleware({"type": "http", "method": method, "path": path, "headers": headers}, None, send))
        return sent[0]["status"] if sent else None

    def _middleware(self):
        async def app(scope, receive, send):
            await send({"type": "http.response.start", "status": 200, "headers": []})
        return runtime.SessionMiddleware(app, "t" * 32, 5000)

    def test_session_cookie_and_host_are_required(self):
        middleware = self._middleware()
        self.assertEqual(self._call(middleware), 200)
        self.assertEqual(self._call(middleware, cookie=None), 403)
        self.assertEqual(self._call(middleware, cookie="piksy_session=" + "x" * 32), 403)
        self.assertEqual(self._call(middleware, host="evil.example:5000"), 403)

    def test_cross_site_writes_are_rejected(self):
        middleware = self._middleware()
        self.assertEqual(self._call(middleware, method="POST", path="/jobs", origin="https://evil.example"), 403)
        self.assertEqual(self._call(middleware, method="POST", path="/jobs", origin="http://127.0.0.1:5000"), 200)

    def test_processing_requests_hold_the_foreground_service(self):
        middleware = self._middleware()
        self.assertEqual(self._call(middleware, method="POST", path="/process/upload"), 200)
        self.assertEqual(self.native.busy, [True, False])
        self.native.fail_busy = True
        self.assertEqual(self._call(middleware, method="POST", path="/process/upload"), 409)
        self.assertEqual(runtime._processing_requests, 0)

    # ── Transcripts and gallery ───────────────────────────────────────────
    def test_deepgram_transcript_keeps_desktop_shape_and_speakers(self):
        data = {"results": {"utterances": [{"start": 0, "end": 1, "transcript": "hi", "speaker": 1,
                                            "words": [{"word": "hi", "punctuated_word": "Hi,", "start": 0, "end": 1, "speaker": 1}]}]}}
        out = runtime.normalize_deepgram(data, "nova-3")
        self.assertEqual(out["_engine"], "deepgram:nova-3")
        self.assertEqual(out["segments"][0]["speaker"], 1)
        self.assertEqual(out["segments"][0]["words"][0], {"word": "Hi,", "start": 0, "end": 1, "speaker": 1})

    def test_deepgram_errors_fall_back_instead_of_crashing(self):
        try:
            import requests
        except ImportError:
            self.skipTest("requests is not installed")
        sys.path.insert(0, str(PROJECT))
        try:
            import providers  # noqa: F401  (the runtime reads providers._NON_RETRYABLE)
        except Exception as error:
            self.skipTest(f"providers unavailable: {error}")
        with tempfile.NamedTemporaryFile(suffix=".mp3") as audio, \
                mock.patch.dict(os.environ, {"DEEPGRAM_API_KEY": "k"}), mock.patch.object(runtime.time, "sleep"):
            response = types.SimpleNamespace(status_code=401)
            rejected = requests.HTTPError("401")
            rejected.response = response
            with mock.patch("requests.post", side_effect=rejected) as post:
                self.assertIsNone(runtime._deepgram_transcribe(audio.name, "hi", None))
                self.assertEqual(post.call_count, 1)                        # a bad key is not retried
            with mock.patch("requests.post", side_effect=requests.ConnectionError("reset")) as post:
                self.assertIsNone(runtime._deepgram_transcribe(audio.name, "hi", None))
                self.assertEqual(post.call_count, 4)                        # 2 attempts x 2 models

    def test_publishing_the_same_clip_twice_reuses_its_gallery_item(self):
        with tempfile.TemporaryDirectory() as root:
            runtime._root = root
            os.makedirs(os.path.join(root, "output"))
            clip = os.path.join(root, "output", "clip.mp4")
            Path(clip).write_bytes(b"video")
            first = runtime._publish(clip)
            self.assertEqual(runtime._publish(clip), first)
            self.assertEqual(len(self.native.published), 1)
            saved = json.loads(Path(root, "output", "_gallery.json").read_text())
            self.assertEqual(saved, {os.path.realpath(clip): first})


if __name__ == "__main__":
    unittest.main(verbosity=1)
