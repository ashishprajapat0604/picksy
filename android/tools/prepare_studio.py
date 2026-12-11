#!/usr/bin/env python3
"""Prepare a reproducible Android copy of the existing Studio, without user data.

Full run: builds the pure-Python Pydantic v1 wheel Chaquopy installs, fetches any
catalogue font missing from fonts/, then copies the engine. With --assets-only (what
the Gradle build runs) it only copies the engine into app/build/generated.

Only an allowlist is copied: the engine modules, the HTML template, the public brand
images, the fonts, the mobile UI and the licence notices. .env, cookies, uploads,
logs and rendered output never enter the APK.
"""
import argparse
import ast
from pathlib import Path
import shutil
import subprocess
import sys
import urllib.request

ANDROID = Path(__file__).resolve().parents[1]
PROJECT = ANDROID.parent
DEST = ANDROID / "app/build/generated/studioAssets/engine"
SOURCES = ("app.py", "providers.py", "select_clips.py", "burn_subtitles.py", "podcast.py",
           "viral_council.py", "publish_kit.py", "joblog.py", "clip_vision.py")
PYDANTIC = "1.10.26"
PUBLIC_ASSETS = (".png", ".ico", ".jpg", ".jpeg", ".webp", ".svg")

# The Android copy of the template opens in the phone's saved theme (dark by default)
# before the first paint, and loads the mobile layer. The desktop template is untouched.
THEME_BOOT = """<script>try {
  var nativeTheme = window.AndroidStudio && AndroidStudio.readTheme && AndroidStudio.readTheme();
  if (nativeTheme === 'dark' || nativeTheme === 'light') localStorage.setItem('shortsai-theme', nativeTheme);
  if (!localStorage.getItem('shortsai-theme')) localStorage.setItem('shortsai-theme', 'dark');
  document.documentElement.dataset.theme = localStorage.getItem('shortsai-theme');
} catch (e) { document.documentElement.dataset.theme = 'dark'; }</script>
"""


def fetch(url):
    return urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": "Piksy-Android/1.1"}), timeout=120)


def dependencies():
    vendor = ANDROID / "vendor"
    vendor.mkdir(exist_ok=True)
    wheel = vendor / f"pydantic-{PYDANTIC}-py3-none-any.whl"
    if not wheel.exists():
        # Pydantic v1's source defaults to pure Python unless --cythonize is set, so a
        # wheel built from the sdist runs on Chaquopy without compiled extensions.
        print(f"Building {wheel.name}", flush=True)
        subprocess.run([sys.executable, "-m", "pip", "wheel", "--no-deps", "--no-binary", "pydantic",
                        f"pydantic=={PYDANTIC}", "-w", str(vendor)], check=True)
        if not wheel.exists():
            raise RuntimeError(f"Expected {wheel.name} in {vendor}; the build produced a different wheel")
    fonts()


def font_catalogue():
    """run.py's FONT_URLS, read with ast so run.py never executes here."""
    tree = ast.parse((PROJECT / "run.py").read_text(encoding="utf-8"))
    for node in tree.body:
        if isinstance(node, ast.Assign) and any(isinstance(t, ast.Name) and t.id == "FONT_URLS" for t in node.targets):
            return ast.literal_eval(node.value)
    raise RuntimeError("FONT_URLS not found in run.py")


def fonts():
    folder = PROJECT / "fonts"
    folder.mkdir(exist_ok=True)
    for name, url in font_catalogue().items():
        target = folder / name
        if target.is_file() and target.stat().st_size > 10_000:
            continue
        print(f"Fetching font {name}", flush=True)
        with fetch(url) as response:
            data = response.read()
        if len(data) < 10_000 or data[:4] not in (b"\x00\x01\x00\x00", b"true", b"OTTO"):
            raise RuntimeError(f"{name}: the download is not a TrueType/OpenType font")
        partial = target.with_suffix(".partial")
        partial.write_bytes(data)
        partial.replace(target)


def android_template():
    template = (PROJECT / "templates/index.html").read_text(encoding="utf-8")
    for marker in ('<html lang="en"', "<head>\n", "</head>", "</body>"):
        if template.count(marker) != 1:
            raise RuntimeError(f"templates/index.html: expected exactly one {marker.strip()!r}")
    template = template.replace('<html lang="en"', '<html class="android-studio" lang="en"')
    template = template.replace("<head>\n", "<head>\n" + THEME_BOOT)
    template = template.replace("</head>", '<link rel="stylesheet" href="/mobile/mobile.css">\n</head>')
    return template.replace("</body>", '<script src="/mobile/mobile.js"></script>\n</body>')


def assets():
    if DEST.exists():
        shutil.rmtree(DEST)
    DEST.mkdir(parents=True)
    for name in SOURCES:
        source = PROJECT / name
        if not source.is_file():
            raise RuntimeError(f"Missing engine source {name}")
        shutil.copy2(source, DEST / name)
    (DEST / "templates").mkdir()
    (DEST / "templates/index.html").write_text(android_template(), encoding="utf-8")
    (DEST / "assets").mkdir()
    for image in sorted((PROJECT / "assets").iterdir()):
        if image.is_file() and image.suffix.lower() in PUBLIC_ASSETS:
            shutil.copy2(image, DEST / "assets" / image.name)
    (DEST / "fonts").mkdir()
    ttf = sorted((PROJECT / "fonts").glob("*.ttf"))
    if not ttf:
        raise RuntimeError("No fonts in fonts/; run android/tools/prepare_studio.py without --assets-only first")
    for font in ttf:
        shutil.copy2(font, DEST / "fonts" / font.name)
    shutil.copytree(ANDROID / "app/src/main/mobile-ui", DEST / "mobile-ui")
    shutil.copy2(ANDROID / "THIRD_PARTY_NOTICES.txt", DEST / "THIRD_PARTY_NOTICES.txt")
    print(f"Studio engine prepared: {len(SOURCES)} modules, {len(ttf)} fonts -> {DEST}", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--assets-only", action="store_true")
    arguments = parser.parse_args()
    if not arguments.assets_only:
        dependencies()
    assets()


if __name__ == "__main__":
    main()
