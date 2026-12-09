#!/usr/bin/env bash
set -euo pipefail
umask 022

repo_root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
cd "$repo_root"

base_iso=${1:-iso_in/android-x86_64-9.0-r2.iso}
system_image=build_tmp/system-wrapper/system.img
new_system_sfs=build_tmp/system-aidroid.sfs
output_iso=iso_out/aidroid-1.0-x86.iso
temporary_iso="${output_iso}.tmp"
temporary_checksum="${output_iso}.sha256.tmp"
expected_base_sha1=1cc85b5ed7c830ff71aecf8405c7281a9c995aa0
llama_server=build_tmp/aidroid-tools/llama-server
aidroid_broker=build_tmp/aidroid-tools/aidroid-broker

for tool in xorriso mksquashfs sha256sum realpath; do
  command -v "$tool" >/dev/null 2>&1 || {
    echo "Required tool is missing: $tool" >&2
    exit 1
  }
done

for path in \
  "$base_iso" \
  "$system_image" \
  build_tmp/AidroidShell.apk \
  "$llama_server" \
  "$aidroid_broker" \
  overlays/aidroid-init.sh \
  overlays/aidroid-lowram.rc \
  catalog/models.json \
  catalog/drivers_index.json \
  overlays/boot/autorun.ico \
  overlays/boot/aidroid_boot_logo_128x128.png \
  overlays/boot/grub_logo_64x64.png; do
  [[ -f "$path" ]] || {
    echo "Required build input is missing: $path" >&2
    exit 1
  }
done

strip_tool=$(command -v llvm-strip || true)
[[ -n "$strip_tool" && -x "$strip_tool" ]] || {
  echo "llvm-strip is required to remove runtime debug symbols." >&2
  exit 1
}
"$strip_tool" --strip-debug "$llama_server"

if [[ "$(basename -- "$base_iso")" == "android-x86_64-9.0-r2.iso" ]]; then
  printf '%s  %s\n' "$expected_base_sha1" "$base_iso" | sha1sum --check -
fi

[[ ! -e "$temporary_iso" && ! -e "$temporary_checksum" ]] || {
  echo "Temporary package output already exists; inspect and remove it first." >&2
  exit 1
}
for existing in "$output_iso" "$output_iso.sha256"; do
  if [[ -e "$existing" && ! -f "$existing" ]]; then
    echo "Output path exists and is not a regular file: $existing" >&2
    exit 1
  fi
done
[[ ! -e "$new_system_sfs" ]] || {
  echo "Refusing to overwrite existing intermediate file: $new_system_sfs" >&2
  exit 1
}
mountpoint -q system_mount || {
  echo "The prepared Android system image must be mounted at system_mount." >&2
  exit 1
}

system_root=$(realpath system_mount)
init_script="$system_root/etc/init.sh"
[[ -f "$init_script" ]] || {
  echo "Android-x86 init script not found in mounted system image." >&2
  exit 1
}

system_build_prop="$system_root/build.prop"
sudo -A sed -i \
  -e '/^ro.config.low_ram=/d' \
  -e '/^dalvik.vm.heapstartsize=/d' \
  -e '/^dalvik.vm.heapgrowthlimit=/d' \
  -e '/^dalvik.vm.heapsize=/d' \
  -e '/^ro.sys.fw.bg_apps_limit=/d' \
  -e '/^persist.sys.purgeable_assets=/d' \
  "$system_build_prop"
cat <<'EOF' | sudo -A tee -a "$system_build_prop" >/dev/null
ro.config.low_ram=true
dalvik.vm.heapstartsize=4m
dalvik.vm.heapgrowthlimit=48m
dalvik.vm.heapsize=128m
ro.sys.fw.bg_apps_limit=2
persist.sys.purgeable_assets=1
EOF

sudo -A install -o root -g root -m 0644 overlays/aidroid-lowram.rc \
  "$system_root/etc/init/aidroid-lowram.rc"

for rc in \
  "$system_root/etc/init/mediaserver.rc" \
  "$system_root/etc/init/mediaextractor.rc" \
  "$system_root/etc/init/mediametrics.rc" \
  "$system_root/vendor/etc/init/android.hardware.bluetooth@1.0-service.btlinux.rc"; do
  [[ -f "$rc" ]] || continue
  sudo -A grep -q '^    disabled$' "$rc" || {
    sudo -A sed -i '/^    class \(main\|hal\)$/a\    disabled' "$rc"
  }
done

if ! sudo -A grep -q '/system/bin/aidroid-init.sh' "$init_script"; then
  sudo -A patch -d "$system_root/etc" -p0 < workflows/aidroid-init-hook.patch
fi

sudo -A install -o root -g root -m 0755 overlays/aidroid-init.sh \
  "$system_root/bin/aidroid-init.sh"
sudo -A install -d -o root -g root -m 0755 "$system_root/etc/aidroid"
sudo -A install -o root -g root -m 0644 catalog/models.json \
  "$system_root/etc/aidroid/models.json"
sudo -A install -o root -g root -m 0644 catalog/drivers_index.json \
  "$system_root/etc/aidroid/drivers_index.json"
sudo -A install -d -o root -g root -m 0755 \
  "$system_root/priv-app/AidroidShell"
sudo -A install -o root -g root -m 0644 build_tmp/AidroidShell.apk \
  "$system_root/priv-app/AidroidShell/AidroidShell.apk"
sudo -A install -o root -g root -m 0755 \
  "$llama_server" "$system_root/bin/llama-server"
sudo -A install -o root -g root -m 0755 \
  "$aidroid_broker" "$system_root/bin/aidroid-broker"

for relative in \
  app/Chrome \
  app/Gmail2 \
  app/Traceur \
  app/LiveWallpapersPicker \
  app/WallpaperBackup \
  app/WallpaperPicker \
  priv-app/Launcher3QuickStep \
  priv-app/Taskbar \
  priv-app/Velvet \
  priv-app/WallpaperCropper; do
  candidate="$system_root/$relative"
  if [[ -d "$candidate" ]]; then
    resolved=$(realpath -e "$candidate")
    [[ "$resolved" == "$system_root/"* ]] || {
      echo "Refusing to remove a path outside the Android system image: $resolved" >&2
      exit 1
    }
    sudo -A rm -rf -- "$resolved"
  fi
done

mkdir -p iso_extract/boot/grub/theme/icons iso_extract/boot/grub/theme \
  iso_extract/efi/boot iso_out
install -m 0644 overlays/boot/autorun.ico iso_extract/autorun.ico
install -m 0644 overlays/boot/aidroid_boot_logo_128x128.png \
  iso_extract/aidroid_boot_logo_128x128.png
install -m 0644 overlays/boot/aidroid_boot_logo_128x128.png \
  iso_extract/boot/grub/theme/aidroid_boot_logo_128x128.png
install -m 0644 overlays/boot/grub_logo_64x64.png \
  iso_extract/boot/grub/theme/icons/android-x86.png
install -m 0644 overlays/boot/grub_logo_64x64.png \
  iso_extract/boot/grub/theme/icons/aidroid.png

sync
sudo -A umount system_mount
mountpoint -q system_mount && {
  echo "Android system image is still mounted." >&2
  exit 1
}

sudo -A chown root:root "$system_image"
sudo -A chmod 0644 "$system_image"
sudo -A mksquashfs "$system_image" "$new_system_sfs" \
  -comp gzip -b 131072 -noappend -processors 2
sudo -A install -o 1001 -g 1001 -m 0644 "$new_system_sfs" \
  iso_extract/system.sfs

xorriso \
  -indev "$base_iso" \
  -outdev "$temporary_iso" \
  -map iso_extract/system.sfs /system.sfs \
  -map iso_extract/initrd.img /initrd.img \
  -map iso_extract/isolinux/isolinux.cfg /isolinux/isolinux.cfg \
  -map iso_extract/efi/boot/android.cfg /efi/boot/android.cfg \
  -map iso_extract/boot/grub/theme/icons/android-x86.png \
    /boot/grub/theme/icons/android-x86.png \
  -map iso_extract/boot/grub/theme/icons/aidroid.png \
    /boot/grub/theme/icons/aidroid.png \
  -map iso_extract/boot/grub/theme/aidroid_boot_logo_128x128.png \
    /boot/grub/theme/aidroid_boot_logo_128x128.png \
  -map iso_extract/autorun.ico /autorun.ico \
  -map iso_extract/aidroid_boot_logo_128x128.png \
    /aidroid_boot_logo_128x128.png \
  -boot_image any replay \
  -commit

xorriso -indev "$temporary_iso" -report_el_torito plain
file "$temporary_iso" "$llama_server" "$aidroid_broker" build_tmp/AidroidShell.apk
sha256sum "$temporary_iso" | awk -v final="$output_iso" \
  '{ print $1 "  " final }' > "$temporary_checksum"
chmod 0644 "$temporary_iso" "$temporary_checksum"
mv -f -- "$temporary_iso" "$output_iso"
mv -f -- "$temporary_checksum" "$output_iso.sha256"
sha256sum --check "$output_iso.sha256"
du -h "$output_iso"
sudo -A rm -f -- "$new_system_sfs"
