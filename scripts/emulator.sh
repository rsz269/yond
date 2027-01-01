#!/usr/bin/env bash
# Builds the app and runs it in an Android emulator, creating and booting the emulator if needed.
#
#   scripts/emulator.sh [run] [--release] [--headless]   build, install and launch (default)
#   scripts/emulator.sh boot [--headless]                only start the emulator
#   scripts/emulator.sh stop                             shut the emulator down
#   scripts/emulator.sh delete                           delete the virtual device, freeing its disk space
set -euo pipefail
cd "$(dirname "$0")/.."

AVD=yond
# Plain AOSP: far smaller than the Google images. Not android-37.0 (revision 6): with emulator 37.3
# its graphics driver aborts on every screenshot and app switch, which restarts the whole system.
IMAGE="system-images;android-36;default;x86_64"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
TOOLS="$ANDROID_HOME/cmdline-tools/latest/bin"
ADB="$ANDROID_HOME/platform-tools/adb"
EMULATOR="$ANDROID_HOME/emulator/emulator"
LOG="${XDG_CACHE_HOME:-$HOME/.cache}/yond-emulator.log"

die() { echo "error: $*" >&2; exit 1; }

command=run variant=debug window=()
for arg in "$@"; do
    case "$arg" in
        run|boot|stop|delete) command=$arg ;;
        --release) variant=release ;;
        --headless) window=(-no-window -no-audio) ;;
        *) sed -n '2,/^set /{/^set /d;s/^# \{0,1\}//;p}' "$0"; exit 1 ;;
    esac
done

# Prints the adb serial of our emulator; other emulators and phones are left alone.
serial() {
    local s name
    for s in $("$ADB" devices | awk '/^emulator-/ {print $1}'); do
        name=$("$ADB" -s "$s" emu avd name 2>/dev/null | head -1 | tr -d '\r') || true
        [[ $name == "$AVD" ]] && { echo "$s"; return 0; }
    done
    return 1
}

install_tools() {
    [[ -x $TOOLS/sdkmanager ]] || die "no Android command-line tools in $TOOLS (set ANDROID_HOME?)"
    local missing=()
    [[ -x $EMULATOR ]] || missing+=(emulator)
    [[ -d $ANDROID_HOME/${IMAGE//;//} ]] || missing+=("$IMAGE")
    if (( ${#missing[@]} )); then "$TOOLS/sdkmanager" --install "${missing[@]}"; fi
}

create_avd() {
    "$EMULATOR" -list-avds | grep -qx "$AVD" && return
    echo "Creating virtual device $AVD"
    echo no | "$TOOLS/avdmanager" create avd --name "$AVD" --package "$IMAGE" --device pixel_7 >/dev/null
    local config="${ANDROID_AVD_HOME:-$HOME/.android/avd}/$AVD.avd/config.ini" setting
    for setting in hw.keyboard=yes hw.gpu.enabled=yes hw.gpu.mode=auto hw.ramSize=2048 disk.dataPartition.size=2G; do
        sed -i "/^${setting%%=*} *=/d" "$config"
        echo "$setting" >>"$config"
    done
}

boot() {
    install_tools
    create_avd
    if ! SERIAL=$(serial); then
        [[ -w /dev/kvm ]] || die "/dev/kvm is not writable; the emulator needs KVM (sudo usermod -aG kvm \$USER)"
        echo "Starting emulator (log: $LOG)"
        mkdir -p "$(dirname "$LOG")"
        setsid nohup "$EMULATOR" -avd "$AVD" -no-boot-anim -no-snapshot-save "${window[@]}" >"$LOG" 2>&1 </dev/null &
        local pid=$!
        until SERIAL=$(serial); do
            kill -0 "$pid" 2>/dev/null || { tail -20 "$LOG" >&2; die "the emulator exited"; }
            sleep 1
        done
    fi
    local deadline=$((SECONDS + 240))
    until [[ $("$ADB" -s "$SERIAL" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r') == 1 ]]; do
        (( SECONDS < deadline )) || die "the emulator did not finish booting; see $LOG"
        sleep 1
    done
    echo "Emulator ready: $SERIAL"
}

case "$command" in
    boot) boot ;;
    run)
        ./gradlew --quiet ":app:assemble${variant^}"
        boot
        "$ADB" -s "$SERIAL" install -r "$(ls -t app/build/outputs/apk/$variant/app-$variant-*.apk | head -1)"
        id=app.yond
        [[ $variant == debug ]] && id+=.debug
        "$ADB" -s "$SERIAL" shell am start -W -n "$id/app.yond.ui.SessionsActivity"
        ;;
    stop) if s=$(serial); then "$ADB" -s "$s" emu kill; else echo "not running"; fi ;;
    delete)
        if serial >/dev/null; then die "the emulator is running; stop it first"; fi
        "$TOOLS/avdmanager" delete avd --name "$AVD"
        ;;
esac
