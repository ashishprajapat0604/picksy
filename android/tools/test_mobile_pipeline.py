#!/usr/bin/env python3
"""Host integration test: the APK's engine folder, served by the Android runtime.

The engine is laid out by prepare_studio.assets() exactly as the APK packages it, and
mobile_runtime.start() serves it on loopback. A fake NativeEngine runs the host's real
ffmpeg/ffprobe, so the original Studio endpoints render real clips. No AI keys are
used: the job is an offline sequential cut.

Needs the runtime dependencies (fastapi, uvicorn, python-multipart) and host ffmpeg.
"""
import importlib.util
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import time
import types
import unittest
import urllib.error
import urllib.request
import uuid
import zipfile

PROJECT = Path(__file__).resolve().parents[2]


def load(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


packaging = load("prepare_studio", PROJECT / "android/tools/prepare_studio.py")
runtime = load("mobile_runtime", PROJECT / "android/app/src/main/python/mobile_runtime.py")


class FakeNative:
    """NativeEngine for the host: real ffmpeg/ffprobe, recorded side effects."""

    def __init__(self):
        self.busy, self.published, self.keys = [], [], {}

    def execute(self, request):
        # The original Popen class, never subprocess.run: the runtime has replaced the
        # module-level Popen that run() uses, so run() would loop back into this method.
        data = json.loads(request)
        process = runtime._ORIGINAL_POPEN(data["args"], stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        try:
            stdout, stderr = process.communicate(timeout=data.get("timeout") or None)
        except subprocess.TimeoutExpired:
            process.kill()
            process.communicate()
            return json.dumps({"returncode": 124, "stdout": "", "stderr": "timed out"})
        return json.dumps({"returncode": process.returncode, "stdout": stdout, "stderr": stderr})

    def keysRead(self):
        return json.dumps(self.keys)

    def keysWrite(self, value):
        self.keys = json.loads(value)

    def setBusy(self, busy):
        self.busy.append(bool(busy))

    def cancelNative(self):
        pass

    def publishVideo(self, path):
        self.published.append(path)
        return f"content://media/external/video/{len(self.published)}"

    def engineInfo(self):
        return json.dumps({"engine": "host ffmpeg", "processing": "on device"})

    def visionStatus(self):
        return "unavailable"   # no AICore on a host; titles use the transcript


@unittest.skipUnless(shutil.which("ffmpeg") and shutil.which("ffprobe"), "host ffmpeg/ffprobe required")
class PipelineTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        for module in ("fastapi", "uvicorn", "multipart"):
            if importlib.util.find_spec(module) is None:
                raise unittest.SkipTest(f"{module} is not installed")
        cls.directory = tempfile.TemporaryDirectory(prefix="piksy-mobile-pipeline-")
        cls.previous_cwd = os.getcwd()
        packaging.DEST = Path(cls.directory.name) / "engine"
        packaging.assets()                                   # the APK's own engine layout
        cls.root = str(packaging.DEST)
        cls.native = FakeNative()
        sys.modules["java"] = types.SimpleNamespace(jclass=lambda name: cls.native)
        cls.token = uuid.uuid4().hex + uuid.uuid4().hex
        cls.port = runtime.start(cls.root, cls.token, 0)
        cls.base = f"http://127.0.0.1:{cls.port}"

    @classmethod
    def tearDownClass(cls):
        runtime.stop()
        time.sleep(0.3)
        os.chdir(cls.previous_cwd)
        cls.directory.cleanup()

    def request(self, method, path, body=None, headers=None, cookie=True):
        request = urllib.request.Request(self.base + path, data=body, method=method, headers=headers or {})
        if cookie:
            request.add_header("Cookie", f"piksy_session={self.token}")
        try:
            with urllib.request.urlopen(request, timeout=60) as response:
                return response.status, response.read(), dict(response.headers)
        except urllib.error.HTTPError as error:
            return error.code, error.read(), dict(error.headers)

    def json(self, method, path, body=None, headers=None):
        status, data, _ = self.request(method, path, body, headers)
        self.assertEqual(status, 200, data[:300])
        return json.loads(data)

    def upload(self, path, field, filename, content, options=None):
        boundary = "piksy" + uuid.uuid4().hex
        parts = []
        if options is not None:
            parts.append(f'--{boundary}\r\nContent-Disposition: form-data; name="options"\r\n\r\n{json.dumps(options)}\r\n'.encode())
        parts.append(f'--{boundary}\r\nContent-Disposition: form-data; name="{field}"; filename="{filename}"\r\n'
                     f'Content-Type: application/octet-stream\r\n\r\n'.encode() + content + b"\r\n")
        parts.append(f"--{boundary}--\r\n".encode())
        return self.request("POST", path, b"".join(parts), {"Content-Type": f"multipart/form-data; boundary={boundary}"})

    def test_1_loopback_requires_the_session_and_blocks_cross_site_writes(self):
        self.assertEqual(self.request("GET", "/health", cookie=False)[0], 403)
        self.assertEqual(self.request("GET", "/health")[0], 200)
        self.assertEqual(self.request("POST", "/api/mobile/cancel", b"", {"Origin": "https://evil.example"})[0], 403)

    def test_2_studio_page_and_mobile_layer_are_served(self):
        status, page, _ = self.request("GET", "/")
        self.assertEqual(status, 200)
        self.assertIn(b'<script src="/mobile/mobile.js"></script>', page)
        self.assertIn(b'class="android-studio"', page)
        self.assertEqual(self.request("GET", "/mobile/mobile.js")[0], 200)
        self.assertEqual(self.request("GET", "/mobile/secret.txt")[0], 404)
        self.assertTrue(self.json("GET", "/api/mobile/info")["on_device"])
        labels = [model["label"] for model in self.json("GET", "/api/fonts")["models"]]
        self.assertIn("GPT-OSS 120B", labels)
        self.assertEqual(self.request("GET", "/api/mobile/notices")[0], 200)

    def test_3_cookie_import_accepts_only_netscape_exports(self):
        self.assertEqual(self.upload("/api/mobile/cookies", "file", "c.txt", b"not cookies")[0], 400)
        line = b".example.com\tTRUE\t/\tTRUE\t2147483647\tsid\tvalue\n"
        status, data, _ = self.upload("/api/mobile/cookies", "file", "cookies.txt", b"# Netscape HTTP Cookie File\n" + line)
        self.assertEqual(status, 200, data)
        self.assertEqual(oct(os.stat(os.path.join(self.root, "cookies.txt")).st_mode & 0o777), "0o600")
        self.assertFalse(self.json("DELETE", "/api/mobile/cookies")["imported"])

    def test_4_original_pipeline_renders_publishes_and_zips_from_disk(self):
        with tempfile.TemporaryDirectory() as scratch:
            source = os.path.join(scratch, "input.mp4")
            subprocess.run(["ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "testsrc2=size=320x568:rate=24",
                            "-f", "lavfi", "-i", "sine=frequency=440", "-t", "7", "-c:v", "libx264",
                            "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-c:a", "aac", "-shortest", source],
                           check=True, timeout=120)
            options = {"clip_mode": "sequential", "chunk_len": 3, "burn_subtitles": False, "show_part_label": False,
                       "show_title": False, "piksy_watermark": False, "publish_kit": False, "viral_council": False,
                       "aspect": "1:1", "encoder": "cpu"}
            status, data, _ = self.upload("/process/upload", "file", "input.mp4", Path(source).read_bytes(), options)
        self.assertEqual(status, 200, data[:300])
        job = json.loads(data)["job_id"]
        deadline = time.monotonic() + 240
        while time.monotonic() < deadline:
            state = self.json("GET", f"/jobs/{job}")
            self.assertNotIn(state["status"], ("failed", "cancelled"), state)
            if state["status"] == "done":
                break
            time.sleep(0.5)
        self.assertEqual(state["status"], "done", state)
        finals = state["final_clips"]
        self.assertGreaterEqual(len(finals), 2)
        self.assertEqual(sorted(self.native.published), sorted(os.path.realpath(p) for p in finals))   # gallery callback
        self.assertIn(True, self.native.busy)
        self.assertEqual(self.native.busy[-1], False)                                                  # service released

        clips = self.json("GET", f"/jobs/{job}/clips")
        status, video, _ = self.request("GET", clips["clips"][0]["download_url"])
        self.assertEqual(status, 200)
        self.assertGreater(len(video), 1000)

        status, archive, headers = self.request("GET", f"/jobs/{job}/clips.zip")
        self.assertEqual(status, 200)
        names = zipfile.ZipFile(io.BytesIO(archive)).namelist()
        self.assertEqual(sorted(names), sorted(os.path.basename(p) for p in finals))
        time.sleep(0.3)
        self.assertEqual([n for n in os.listdir(os.path.join(self.root, "output")) if n.startswith("piksy-clips-")], [])


if __name__ == "__main__":
    unittest.main(verbosity=1)
