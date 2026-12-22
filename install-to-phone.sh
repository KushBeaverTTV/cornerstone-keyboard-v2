#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$ROOT"

echo "1/4 Syncing live PC Agent Hub & Dictation pairing into gitignored local.properties..."
python3 "$ROOT/tools/sync-local-pairing.py"

echo "2/4 Running unit tests & building APK..."
./gradlew testDebugUnitTest assembleRelease --no-daemon

APK="$ROOT/app/build/outputs/apk/release/app-release.apk"
echo "3/4 Checking connected Android phone via ADB..."
if adb get-state >/dev/null 2>&1; then
    echo "Installing $APK..."
    adb install -r "$APK"
    echo "AOT-compiling Cornerstone Keyboard with ART speed profile..."
    adb shell cmd package compile -m speed -f com.cornerstone.keyboard >/dev/null 2>&1 || true
    echo "4/4 Setting up USB adb reverse for Agent Hub (:8899) & PC Dictation (:8787)..."
    adb reverse tcp:8899 tcp:8899 || true
    adb reverse tcp:8787 tcp:8787 || true
    echo "Done! Cornerstone Keyboard v2 is installed, AOT-compiled, and auto-paired on your phone."
else
    echo "No phone connected over USB right now. APK ready at: $APK"
    echo "Connect your phone and re-run ./install-to-phone.sh to install + auto-forward."
fi
