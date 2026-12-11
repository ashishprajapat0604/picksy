# Piksy Android Studio · Beta

Piksy runs the original Studio interface and Python video pipeline **inside the Android APK**. Bundled FFmpeg/FFprobe performs downloading post-processing, trimming, framing, overlays, subtitle rendering and encoding on the phone. Gemini, Deepgram, Groq and OpenRouter remain the online AI providers configured through the original **Keys** screen. A computer or separate processing server is not required after installation.

## Studio features

The APK packages the repository's existing `app.py`, provider and processing modules, HTML interface, assets and full font catalogue. The Android build injects a mobile layout into a copy of the interface; the desktop template is unchanged.

- Local video import and supported online video links, including the original download retries and quality choices.
- All existing selection modes: highlights, hook editing, podcast selection and consecutive parts; model choice, custom briefs, clip counts and lengths remain available.
- Original platform presets, aspect ratios, crop/fit framing and series labels.
- Original caption styles, Hindi/English/Hinglish and dual layouts, fonts, colours, timing, sizes and movable overlay preview.
- **Edit layout:** tap the preview for a full-screen 9:16 editor. Drag to move captions, headline and logo; pinch with two fingers to resize them; a safe-zone overlay shows where Reels/Shorts buttons cover the frame.
- Titles, branding, custom logos and watermark controls.
- Original council review, publishing kit, individual downloads, posting sheets and batch ZIP export.
- Encrypted storage for all four provider keys using Android Keystore.
- **On-device vision · Beta:** on phones with Gemini Nano (Pixel 10 and 11 series, among others), four frames of each clip are described on the phone through Android AICore and given to the title writer alongside the transcript. Free, offline and quota-free; the transcript stays the source of truth. AICore downloads the model once; **⋯ → Device & engine** shows its status. Android blocks on-device AI while an app is in the background, so keep Piksy open while titles are written; otherwise those clips get transcript-only titles. Phones without Gemini Nano skip this step.
- A foreground processing notification with cancellation. Finished clips also save to `Movies/Piksy`.

Android additions carry **Beta** badges: saved clips and native sharing, device/engine information, download-cookie import, cancellation, and the additional mobile draft/history tools available under **⋯**. The previous native Media3 implementation remains available as **Quick editor · Beta** from Saved clips. The two editors cannot process concurrently.

The Studio renders one clip at a time to limit phone memory use, using the original H.264/libass output pipeline. ZIPs stream from temporary disk files instead of collecting all videos in memory. The app uses a private authenticated loopback connection between its display and embedded engine; API keys are not passed to JavaScript.

## Install and use

1. Install `app/build/outputs/apk/debug/app-debug.apk` on Android 10 or later, on a 64-bit ARM device. The universal debug APK also includes x86_64 for emulator testing.
2. Open **Keys** and configure the same providers used in the desktop Studio. Sequential cuts with captions and AI post-processing disabled can run offline.
3. Choose a source, configure the existing Studio sections and tap **Generate clips**. Grant notification permission if you want processing controls in notifications.
4. Open finished clips in Studio or **⋯ → Saved clips**, or use your phone's gallery under `Movies/Piksy`. ZIPs and posting sheets save to `Download/Piksy`.

For an online source requiring sign-in, **⋯ → Import download cookies · Beta** accepts a Netscape-format `cookies.txt` export. The file stays in private app storage. Online sites and provider quotas can affect downloads and AI requests; the app retains the original fallback and retry mechanisms. No real provider credentials are bundled.

## Build

Requirements: Python **3.12**, JDK 17 or 21, Android SDK platform 36 and build-tools 35.0.0. Gradle 8.13, Android Gradle Plugin 8.13.2 and Chaquopy 17.2.0 are pinned. FFmpegKit full-gpl 8.1.9 bundles libx264 and libass for parity with the existing renderer.

From the repository root:

```sh
python3.12 android/tools/prepare_studio.py
bash android/tools/verify.sh
./android/gradlew -p android testDebugUnitTest lintDebug assembleDebug
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
```

Set `ANDROID_HOME` to your SDK, or create ignored `android/local.properties` with `sdk.dir=/absolute/path/to/Android/Sdk`. If Python 3.12 isn't on your PATH, set `PIKSY_BUILD_PYTHON` to its executable. On Windows, use `python` and `android\gradlew.bat`, or open `android` in Android Studio.

`prepare_studio.py` builds a pure-Python Pydantic v1 wheel compatible with the existing FastAPI schemas, fetches missing catalogue fonts, then copies only the allowlisted engine sources and public assets. It excludes `.env`, cookies, uploads, logs and rendered output. Generated files live under ignored `android/vendor` and `app/build`.

On Linux x86_64, this helper installs tools under `/tmp`, checks download checksums and accepts Android SDK licenses:

```sh
python3 android/tools/bootstrap_build.py
```

It requires internet access and roughly 3 GB of free space. Its local debug signing identity is preserved in ignored `android/.android-user` across temporary-tool cleanup. The GitHub **Android APK** workflow also prepares and builds this source; it must be triggered after pushing the repository. The debug APK is for local installation. Release signing uses your own signing key. Android cannot update an installed debug APK signed with another key: preserve needed clips and keys before uninstalling an older debug build if Android reports that conflict.

## Checks

```sh
bash android/tools/verify.sh
python3.12 android/tools/test_mobile_runtime.py
# Requires the runtime dependencies and host ffmpeg/ffprobe:
python3.12 android/tools/test_mobile_pipeline.py
./android/gradlew -p android testDebugUnitTest lintDebug assembleDebug
```

Host integration tests do not validate Android media libraries or live AI services. Device testing should check Hindi shaping, audio/video sync, background execution, cancellation, gallery access and your target phone's thermal/storage limits. Android may terminate long work; completed exports persist and interrupted jobs are marked failed after process restart. Automatic checkpoint resume is not implemented.

Bundled component source and licensing references are in [THIRD_PARTY_NOTICES.txt](THIRD_PARTY_NOTICES.txt), including the GPL FFmpeg variant's corresponding-source requirements.
