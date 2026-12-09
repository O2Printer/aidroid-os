#!/system/bin/sh

LOG=/data/aidroid/init.log
mkdir -p /data/aidroid

log_line() {
    echo "$(date '+%Y-%m-%d %H:%M:%S') $*" >> "$LOG"
}

setup_zram() {
    total_kb=$(awk '/^MemTotal:/ { print $2; exit }' /proc/meminfo)
    [ -n "$total_kb" ] || return 1
    if [ "$total_kb" -le 2097152 ]; then
        zram_kb=524288
    elif [ "$total_kb" -le 4194304 ]; then
        zram_kb=786432
    else
        return 0
    fi
    [ -e /sys/block/zram0/disksize ] || {
        log_line "ZRAM unavailable: /sys/block/zram0/disksize is absent"
        return 1
    }

    if awk '$1 == "/dev/block/zram0" || $1 == "/dev/zram0" { found = 1 } END { exit !found }' \
        /proc/swaps; then
        log_line "ZRAM already active"
        return 0
    fi

    configured_bytes=$(cat /sys/block/zram0/disksize 2>/dev/null)
    case "$configured_bytes" in
        ''|*[!0-9]*)
            log_line "Unable to read a valid zram0 size"
            return 1
            ;;
    esac
    if [ "$configured_bytes" -gt 0 ]; then
        log_line "ZRAM is configured but inactive; leaving it unchanged"
        return 1
    fi

    if [ -e /sys/block/zram0/comp_algorithm ]; then
        if grep -qw lz4 /sys/block/zram0/comp_algorithm; then
            echo lz4 > /sys/block/zram0/comp_algorithm 2>/dev/null || true
        elif grep -qw lzo /sys/block/zram0/comp_algorithm; then
            echo lzo > /sys/block/zram0/comp_algorithm 2>/dev/null || true
        fi
    fi
    echo "${zram_kb}K" > /sys/block/zram0/disksize 2>/dev/null || {
        log_line "Unable to configure low-RAM ZRAM"
        return 1
    }

    if [ -x /system/bin/mkswap ] && [ -x /system/bin/swapon ]; then
        if /system/bin/mkswap /dev/block/zram0 >> "$LOG" 2>&1 &&
            /system/bin/swapon -p 100 /dev/block/zram0 >> "$LOG" 2>&1; then
            log_line "ZRAM active with ${zram_kb} KiB (lz4/lzo) for ${total_kb} KiB RAM"
        else
            log_line "ZRAM was configured but could not be activated"
            return 1
        fi
    else
        log_line "ZRAM utilities unavailable; configured device but did not activate swap"
        return 1
    fi
}

setup_swapfile() {
    swapfile=/data/swapfile
    if awk '$1 ~ "^/data/swapfile$" { found = 1 } END { exit !found }' /proc/swaps; then
        log_line "Disk swapfile already active"
        return 0
    fi
    [ -d /data ] || return 1
    if [ ! -f "$swapfile" ]; then
        if command -v fallocate >/dev/null 2>&1; then
            fallocate -l 512M "$swapfile" 2>>"$LOG" || dd if=/dev/zero of="$swapfile" bs=1M count=512 status=none 2>>"$LOG"
        elif command -v dd >/dev/null 2>&1; then
            dd if=/dev/zero of="$swapfile" bs=1M count=512 status=none 2>>"$LOG"
        else
            log_line "No fallocate or dd available for swapfile"
            return 1
        fi
    fi
    chmod 600 "$swapfile" 2>/dev/null || true
    if [ -x /system/bin/mkswap ] && [ -x /system/bin/swapon ]; then
        /system/bin/mkswap "$swapfile" >> "$LOG" 2>&1 &&
            /system/bin/swapon -p 10 "$swapfile" >> "$LOG" 2>&1 &&
            log_line "Disk swapfile active at $swapfile" || {
                log_line "Disk swapfile could not be activated"
                return 1
            }
    else
        log_line "mkswap/swapon unavailable for disk swapfile"
        return 1
    fi
}

keep_wifi_awake() {
    if [ -x /system/bin/rfkill ]; then
        /system/bin/rfkill unblock all >> "$LOG" 2>&1
    fi
    for radio in /sys/class/rfkill/rfkill*; do
        [ -d "$radio" ] || continue
        radio_type=$(cat "$radio/type" 2>/dev/null)
        case "$radio_type" in
            wlan|bluetooth)
                echo 0 > "$radio/soft" 2>/dev/null
                ;;
        esac
    done
    if [ -x /system/bin/iw ]; then
        for network in /sys/class/net/*; do
            [ -d "$network/wireless" ] || continue
            interface=$(basename "$network")
            /system/bin/iw dev "$interface" set power_save off >> "$LOG" 2>&1
        done
    fi
}

scan_bus() {
    bus_name=$1
    bus_dir=$2
    for device in "$bus_dir"/*; do
        [ -d "$device" ] || continue
        vendor=$(cat "$device/vendor" 2>/dev/null)
        device_id=$(cat "$device/device" 2>/dev/null)
        modalias=$(cat "$device/modalias" 2>/dev/null)
        driver=unbound
        if [ -L "$device/driver" ]; then
            driver=$(basename "$(readlink "$device/driver")")
        fi
        [ -n "$vendor$device_id$modalias" ] || continue
        printf '%s path=%s vendor=%s device=%s driver=%s modalias=%s\n' \
            "$bus_name" "$device" "${vendor:-unknown}" "${device_id:-unknown}" \
            "$driver" "${modalias:-unknown}"
    done
}

write_manifest() {
    data_dir=$1
    manifest="$data_dir/hw_manifest.log"
    {
        echo "Aidroid hardware manifest"
        echo "Timestamp: $(date '+%Y-%m-%d %H:%M:%S')"
        echo
        echo "[memory]"
        grep -E '^(MemTotal|MemAvailable|SwapTotal|SwapFree):' /proc/meminfo
        echo
        echo "[cpu]"
        grep -E '^(model name|Hardware|Processor|cpu cores):' /proc/cpuinfo | sort -u
        echo
        echo "[pci]"
        scan_bus pci /sys/bus/pci/devices
        echo
        echo "[usb]"
        scan_bus usb /sys/bus/usb/devices
        echo
        echo "[i2c]"
        scan_bus i2c /sys/bus/i2c/devices
        echo
        if command -v lspci >/dev/null 2>&1; then
            echo "[lspci]"
            lspci -nn
        fi
        if command -v lsusb >/dev/null 2>&1; then
            echo "[lsusb]"
            lsusb
        fi
        echo
        echo "[driver_recommendations]"
        scan_bus pci /sys/bus/pci/devices | grep 'driver=unbound' |
            sed 's/^/Suggestion only; review device: /'
        scan_bus usb /sys/bus/usb/devices | grep 'driver=unbound' |
            sed 's/^/Suggestion only; review device: /'
        echo "No driver modules were installed or loaded."
    } > "$manifest" 2>&1
    log_line "Hardware manifest written to $manifest"
}

start_broker() {
    if [ ! -x /system/bin/aidroid-broker ]; then
        log_line "aidroid-broker binary is not installed"
        return 1
    fi
    if [ -S /dev/socket/aidroid-broker ]; then
        log_line "aidroid-broker socket already exists"
        return 0
    fi
    /system/bin/aidroid-broker >> /data/aidroid/broker.log 2>&1 &
    broker_pid=$!
    sleep 1
    if [ -S /dev/socket/aidroid-broker ]; then
        log_line "aidroid-broker started with a package-UID-restricted socket"
        return 0
    fi
    if kill -0 "$broker_pid" 2>/dev/null; then
        log_line "aidroid-broker started and is waiting for its package UID or socket"
        return 0
    fi
    log_line "aidroid-broker failed to create its socket; see broker.log"
    return 1
}

find_aidroid_data() {
    for volume in /storage/*; do
        [ -d "$volume" ] || continue
        case "$volume" in
            /storage/emulated|/storage/self) continue ;;
        esac
        if [ -d "$volume/Aidroid_Data" ]; then
            echo "$volume/Aidroid_Data"
            return 0
        fi
    done
    return 1
}

setup_zram
setup_swapfile
keep_wifi_awake
log_line "Wi-Fi power-save disabled when iw is available; network association requires user choice"
start_broker

attempt=0
while [ "$attempt" -lt 60 ]; do
    aidroid_data=$(find_aidroid_data)
    if [ -n "$aidroid_data" ] && [ -w "$aidroid_data" ]; then
        mkdir -p "$aidroid_data/models"
        write_manifest "$aidroid_data"
        break
    fi
    attempt=$((attempt + 1))
    sleep 5
done

if [ "$attempt" -eq 60 ]; then
    log_line "No writable Ventoy Aidroid_Data directory found"
fi

attempt=0
while [ "$attempt" -lt 90 ] && [ "$(getprop sys.boot_completed)" != "1" ]; do
    sleep 2
    attempt=$((attempt + 1))
done

if [ "$(getprop sys.boot_completed)" = "1" ]; then
    settings put global enable_freeform_support 1 >> "$LOG" 2>&1
    settings put global force_resizable_activities 1 >> "$LOG" 2>&1
    log_line "Freeform and resizable activity settings requested"
fi

keep_wifi_awake
log_line "Initialization finished"
