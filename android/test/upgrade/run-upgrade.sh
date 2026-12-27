#!/usr/bin/env bash
# Disposable GitHub Actions emulator only. Never start ASH MainActivity, elevate adb, or read real data.
set -euo pipefail
umask 077
: "${V41_APK:?Path to verified signed 4.1.0 APK}" "${V43_APK:?Path to verified signed 4.3.0 APK}" "${TEST_APK:?Path to same-signed testOnly probe}"
[[ "${GITHUB_ACTIONS:-}" == true && "${RUNNER_OS:-}" == Linux ]] || { echo 'Disposable CI emulator required' >&2; exit 1; }
app=com.ashdelivery.driver.diagnostic
test_app=com.ashdelivery.ciupgradetest
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:?Android SDK required}}
bt="$sdk/build-tools/${ASH_BUILD_TOOLS:-36.0.0}"
cert=a8371f1764a6b55721c145433ef27813454b1061c13d43d245bde8dc73cc6e39
[[ "$(sha256sum "$V41_APK" | cut -d' ' -f1)" == 88894c9d71302360984797334d7e7a8220d88d460105a71dd6949d380cd91f83 ]]
for apk in "$V41_APK" "$V43_APK" "$TEST_APK"; do
  signer=$("$bt/apksigner" verify --print-certs "$apk" | awk '/^Signer #[0-9]+ certificate SHA-256 digest:/ {print tolower($NF)}')
  [[ "$signer" == "$cert" ]] || { echo 'Unexpected signer' >&2; exit 1; }
done
serial=$(adb get-serialno)
[[ "$serial" =~ ^emulator-[0-9]+$ ]] || { echo 'Android emulator required' >&2; exit 1; }
device(){ adb -s "$serial" "$@"; }
shell(){ device shell "$@" | tr -d '\r'; }
[[ "$(shell getprop ro.kernel.qemu)" == 1 || "$(shell getprop ro.boot.qemu)" == 1 ]]
[[ "$(shell getprop ro.build.version.sdk)" == 36 && "$(shell getprop ro.product.cpu.abi)" == x86_64 ]]
[[ "$(shell am get-current-user)" == 0 ]]
[[ -z "$(shell pm list packages -u "$app")" && -z "$(shell pm list packages -u "$test_app")" ]] || { echo 'Require fresh emulator without ASH data' >&2; exit 1; }
# Connectivity only. Do not change the device security configuration.
shell cmd connectivity airplane-mode enable
shell svc wifi disable
shell svc data disable
sleep 3
[[ "$(shell settings get global airplane_mode_on)" == 1 ]]
uid_of_app() {
  shell pm list packages -U "$app" | awk -v p="package:$app" '$1==p && $2 ~ /^uid:/ {sub(/^uid:/,"",$2);print $2}'
}
probe() {
  local result
  result=$(shell am instrument -w -r -e step "$1" "$test_app/.Probe")
  if ! grep -Fxq "INSTRUMENTATION_RESULT: ash_result=OK_$1" <<< "$result" ||
     ! grep -Fxq "INSTRUMENTATION_CODE: -1" <<< "$result"; then
    echo "Offline WebView verification failed: $1" >&2
    grep -E '^INSTRUMENTATION_(CODE:|RESULT: ash_result=)' <<< "$result" >&2 || true
    exit 1
  fi
  echo "PASS: $1, offline WebView draft + exact PNG ArrayBuffer in the target app"
}
device install --no-incremental "$V41_APK"
uid_before=$(uid_of_app)
[[ "$uid_before" =~ ^[0-9]+$ ]]
device install -t --no-incremental "$TEST_APK"
probe write
shell am force-stop "$app"
probe before
shell am force-stop "$app"
device install -r --no-incremental "$V43_APK"
[[ "$(uid_of_app)" == "$uid_before" ]] || { echo 'Application UID changed' >&2; exit 1; }
probe after
echo 'PASS: API 36 signed in-place upgrade 4.1.0 (6) to 4.3.0 (8) kept UID, WebView localStorage draft and pending IndexedDB image.'
