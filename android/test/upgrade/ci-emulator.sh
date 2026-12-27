#!/usr/bin/env bash
# Nothing is installed on a developer's connected phone. Use a disposable GitHub runner only.
set -euo pipefail
[[ "${GITHUB_ACTIONS:-}" == true && "${RUNNER_OS:-}" == Linux && "${RUNNER_ENVIRONMENT:-}" == github-hosted ]]
: "${ANDROID_HOME:?}" "${RUNNER_TEMP:?}"
export ANDROID_AVD_HOME="$RUNNER_TEMP/avd"
mkdir -p "$ANDROID_AVD_HOME"
image='system-images;android-36;google_apis;x86_64'
sdkmanager --install emulator "$image" >/dev/null
test -c /dev/kvm
sudo chown "$(id -u)" /dev/kvm
avdmanager create avd --name ash_update --package "$image" --device pixel_7 <<< no
"$ANDROID_HOME/emulator/emulator" -avd ash_update -no-window -no-boot-anim -noaudio -gpu swiftshader_indirect -no-snapshot >"$RUNNER_TEMP/emulator.log" 2>&1 &
emulator_pid=$!
trap 'kill "$emulator_pid" 2>/dev/null || true' EXIT
timeout 150 adb wait-for-device
timeout 240 bash -c 'until adb shell getprop sys.boot_completed | tr -d "\r" | grep -q "^1$"; do sleep 2; done'
adb shell input keyevent 82
bash "$(dirname "$0")/run-upgrade.sh"
