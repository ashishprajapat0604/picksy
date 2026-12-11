#!/usr/bin/env bash
# Fast source checks without the Android SDK (see tools/Verify.java).
set -euo pipefail
cd "$(dirname "$0")/../.."
java android/tools/Verify.java android
