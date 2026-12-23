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
    # cornerstone-android-bridge uses 127.0.0.1:8788 on loopback when :8787 is held by another service.
    DICT_LOCAL_PORT=8787
    if python3 -c 'import socket; s=socket.create_connection(("127.0.0.1", 8788), 0.3); s.close()' 2>/dev/null; then
        DICT_LOCAL_PORT=8788
    fi
    adb reverse tcp:8787 "tcp:$DICT_LOCAL_PORT" || true
    echo "Done! Cornerstone Keyboard v2 is installed, AOT-compiled, and auto-paired on your phone (PC dictation -> localhost:$DICT_LOCAL_PORT)."
else
    echo "No phone connected over USB right now. APK ready at: $APK"
    echo "Connect your phone and re-run ./install-to-phone.sh to install + auto-forward."
fi
