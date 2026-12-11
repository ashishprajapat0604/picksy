#!/usr/bin/env python3
"""Build locally with tools isolated under /tmp; does not install system packages.

Downloads a Temurin JDK, Gradle and Google's SDK, verifies archive checksums,
accepts Android SDK licenses, then runs source checks, lint and assembleDebug.
Requires Linux x86_64, Python 3.12+, network access and ~3 GB free space.
"""
import hashlib
import json
import os
from pathlib import Path
import platform
import shutil
import subprocess
import tarfile
import urllib.request
import zipfile

ROOT = Path(__file__).resolve().parents[1]
CACHE = Path("/tmp/piksy-android-tools")
SDK_HASH = "4e4c464f145a7512b57d088ac6c278c03c9eea610886b35a5e0804e74eedf583"
SDK_URL = "https://dl.google.com/android/repository/commandlinetools-linux-15859902_latest.zip"


def fetch(url):
    request = urllib.request.Request(url, headers={"User-Agent": "Piksy-Android-Build/1.0"})
    return urllib.request.urlopen(request, timeout=180)


def download(url, filename, checksum):
    target = CACHE / filename
    if target.exists():
        with target.open("rb") as cached:
            if hashlib.file_digest(cached, "sha256").hexdigest() == checksum:
                return target
    print(f"Downloading {filename}", flush=True)
    partial = target.with_suffix(target.suffix + ".partial")
    digest = hashlib.sha256()
    with fetch(url) as response, partial.open("wb") as output:
        downloaded = 0
        next_update = 32 * 1024 * 1024
        while data := response.read(1024 * 1024):
            output.write(data)
            digest.update(data)
            downloaded += len(data)
            if downloaded >= next_update:
                print(f"  {filename}: {downloaded // (1024 * 1024)} MiB", flush=True)
                next_update += 32 * 1024 * 1024
    if digest.hexdigest() != checksum:
        partial.unlink(missing_ok=True)
        raise RuntimeError(f"Checksum mismatch for {filename}")
    partial.replace(target)
    return target


def unzip(archive, destination):
    destination.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(archive) as zipped:
        for info in zipped.infolist():
            path = (destination / info.filename).resolve()
            if not path.is_relative_to(destination.resolve()):
                raise RuntimeError("Unsafe archive entry")
            zipped.extract(info, destination)
            mode = (info.external_attr >> 16) & 0o777
            if mode and path.is_file():
                path.chmod(mode)


def main():
    if platform.system() != "Linux" or platform.machine() not in ("x86_64", "amd64"):
        raise SystemExit("This helper supports Linux x86_64; use Android Studio or the GitHub build elsewhere.")
    CACHE.mkdir(parents=True, exist_ok=True)
    java_root = CACHE / "java"
    if not (java_root / "bin/java").exists():
        # The Adoptium API provides the official download URL and SHA-256 for this platform.
        with fetch("https://api.adoptium.net/v3/assets/latest/21/hotspot?architecture=x64&image_type=jdk&os=linux&vendor=eclipse") as response:
            asset = json.load(response)[0]
        package = asset["binary"]["package"]
        archive = download(package["link"], "temurin-21.tar.gz", package["checksum"])
        unpacked = CACHE / "java-unpacked"
        unpacked.mkdir(exist_ok=True)
        with tarfile.open(archive) as tar:
            tar.extractall(unpacked, filter="data")
        found = next(unpacked.glob("*/bin/java")).parents[1]
        shutil.move(str(found), java_root)

    gradle = CACHE / "gradle-8.13/bin/gradle"
    if not gradle.exists():
        url = "https://downloads.gradle.org/distributions/gradle-8.13-bin.zip"
        with fetch(url + ".sha256") as response:
            checksum = response.read().decode().strip().split()[0]
        unzip(download(url, "gradle-8.13-bin.zip", checksum), CACHE)

    sdk = CACHE / "sdk"
    manager = sdk / "cmdline-tools/latest/bin/sdkmanager"
    if not manager.exists():
        unpacked = CACHE / "sdk-unpacked"
        unzip(download(SDK_URL, "android-commandline-tools.zip", SDK_HASH), unpacked)
        manager.parent.parent.parent.mkdir(parents=True, exist_ok=True)
        shutil.move(str(unpacked / "cmdline-tools"), manager.parent.parent)

    home = CACHE / "home"
    home.mkdir(exist_ok=True)
    environment = os.environ.copy()
    environment.update({
        "JAVA_HOME": str(java_root), "ANDROID_HOME": str(sdk), "ANDROID_SDK_ROOT": str(sdk),
        # Keep the local debug signing identity across /tmp cleanup. SDK and
        # dependency caches remain disposable; this directory is git-ignored.
        "ANDROID_USER_HOME": str(ROOT / ".android-user"), "GRADLE_USER_HOME": str(CACHE / "gradle-home"),
        "JAVA_TOOL_OPTIONS": f"-Duser.home={home}",
        "PATH": str(java_root / "bin") + os.pathsep + environment.get("PATH", ""),
    })
    python = shutil.which("python3.12")
    if not python:
        raise SystemExit("Python 3.12 is required to package the on-device Studio runtime.")
    environment["PIKSY_BUILD_PYTHON"] = python
    subprocess.run([python, str(ROOT / "tools/prepare_studio.py")], env=environment, check=True)
    if not (sdk / "platforms/android-36/android.jar").exists() or not (sdk / "build-tools/35.0.0/aapt2").exists():
        print("Installing Android SDK packages and accepting SDK licenses (details in /tmp/piksy-android-tools/sdk-install.log)", flush=True)
        with (CACHE / "sdk-install.log").open("w") as log:
            subprocess.run([str(manager), f"--sdk_root={sdk}", "platforms;android-36", "build-tools;35.0.0"],
                           input="y\n" * 100, text=True, env=environment, stdout=log, stderr=subprocess.STDOUT, check=True)
    subprocess.run(["bash", str(ROOT / "tools/verify.sh")], env=environment, check=True)
    subprocess.run([str(gradle), "-p", str(ROOT), "--no-daemon", "--console=plain",
                    "wrapper", "--gradle-version", "8.13", "testDebugUnitTest", "lintDebug", "assembleDebug", "assembleDebugAndroidTest"],
                   env=environment, check=True)
    print(f"APK: {ROOT / 'app/build/outputs/apk/debug/app-debug.apk'}", flush=True)


if __name__ == "__main__":
    main()
