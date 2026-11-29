#!/bin/sh
if [ -z "${BASH_VERSION:-}" ]; then
    exec bash "$0" "$@"
fi

set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
export ANDROID_HOME="${ANDROID_HOME:-/data/data/com.termux/files/home/android-sdk}"

cd "$REPO_ROOT/android"

./gradlew :app:assembleRelease \
    --no-daemon \
    --max-workers=1 \
    -Dorg.gradle.jvmargs=-Xmx1024m \
    -Dkotlin.daemon.jvmargs=-Xmx768m \
    -x lintVitalAnalyzeRelease \
    -x lintVitalReportRelease \
    -x lintVitalRelease

apk=""
for candidate in app/build/outputs/apk/release/*.apk; do
    if [ -f "$candidate" ]; then
        apk="$candidate"
        break
    fi
done

if [ -z "$apk" ]; then
    echo "Derleme başarılı ama APK bulunamadı: app/build/outputs/apk/release/" >&2
    exit 1
fi

cp "$apk" /sdcard/yoriva-release.apk
echo "APK hazır: /sdcard/yoriva-release.apk"
