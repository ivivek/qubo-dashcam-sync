#!/bin/bash
# Build script for the Dashcam Sync Android app
# Usage: bash build.sh [build|install|clean]

set -e
cd "$(dirname "$0")"

if [ -z "$JAVA_HOME" ] && [ -d /opt/jbr ]; then
    export JAVA_HOME=/opt/jbr
fi
if [ -z "$ANDROID_HOME" ] && [ -d /opt/android-sdk ]; then
    export ANDROID_HOME=/opt/android-sdk
fi
export ANDROID_SDK_ROOT="$ANDROID_HOME"
echo "Using JAVA_HOME: $JAVA_HOME"
echo "Using ANDROID_HOME: $ANDROID_HOME"

chmod +x ./gradlew
case ${1:-build} in
    build)
        ./gradlew assembleDebug
        echo "APK: app/build/outputs/apk/debug/app-debug.apk"
        ;;
    install)
        ./gradlew installDebug
        adb shell am start -n io.github.ivivek.dashcamsync/.MainActivity
        ;;
    clean)
        ./gradlew clean
        ;;
    *)
        echo "Usage: $0 [build|install|clean]"
        exit 1
        ;;
esac
echo "Done!"
