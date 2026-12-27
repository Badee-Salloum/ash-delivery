#!/usr/bin/env bash
# Build the test-only instrumentation APK in runner temp. Signing is a separate trusted step.
set -euo pipefail
umask 077
[[ $# == 1 ]] || { echo 'Usage: bash build-probe.sh <aligned-unsigned-test.apk>' >&2; exit 2; }
src=$(cd "$(dirname "$0")" && pwd)
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:?Android SDK required}}
bt="$sdk/build-tools/${ASH_BUILD_TOOLS:-36.0.0}"
platform="$sdk/platforms/android-36/android.jar"
out=$(realpath -m "$1")
[[ ! -e "$out" && "$out" == *.apk && -r "$platform" ]] || { echo 'Check output and API 36 platform' >&2; exit 2; }
work=$(mktemp -d "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/ash-ci-test.XXXXXXXX")
trap 'rm -rf "$work"' EXIT
mkdir "$work/classes" "$work/dex"
javac --release 8 -encoding UTF-8 -proc:none -cp "$platform" -d "$work/classes" "$src/Probe.java"
jar cf "$work/classes.jar" -C "$work/classes" .
"$bt/d8" --release --lib "$platform" --min-api 36 --output "$work/dex" "$work/classes.jar"
"$bt/aapt2" link -I "$platform" --manifest "$src/AndroidManifest.xml" -A "$src/assets" -o "$work/base.apk"
(cd "$work/dex" && zip -q -0 "$work/base.apk" classes.dex)
"$bt/zipalign" -f 4 "$work/base.apk" "$out"
"$bt/zipalign" -c 4 "$out"
echo 'Built test-only, offline instrumentation APK. Sign with the same signer and keep on this runner only.'
