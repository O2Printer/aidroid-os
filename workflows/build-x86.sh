#!/usr/bin/env bash
set -euo pipefail

if [[ $# -ne 2 ]]; then
  echo "Usage: $0 BASE_ISO OUTPUT_ISO" >&2
  exit 2
fi

base_iso=$1
output_iso=$2

if [[ ! -f "$base_iso" ]]; then
  echo "Base ISO not found: $base_iso" >&2
  exit 1
fi
if ! command -v xorriso >/dev/null 2>&1; then
  echo "xorriso is required to package the ISO." >&2
  exit 1
fi

repo_root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
output_dir=$(dirname -- "$output_iso")
mkdir -p "$output_dir"
output_iso="$(cd -- "$output_dir" && pwd)/$(basename -- "$output_iso")"
base_iso=$(realpath -- "$base_iso")

if [[ "$base_iso" == "$output_iso" ]]; then
  echo "Output ISO must not overwrite the base ISO." >&2
  exit 1
fi
if [[ -e "$output_iso" ]]; then
  echo "Output already exists; refusing to overwrite: $output_iso" >&2
  exit 1
fi

report=$(mktemp)
trap 'rm -f -- "$report"' EXIT

echo "Checking source ISO boot metadata..."
xorriso -indev "$base_iso" -report_el_torito plain 2>&1 | tee "$report"
if ! grep -qi 'El Torito' "$report"; then
  echo "The source ISO has no detectable El Torito boot metadata." >&2
  exit 1
fi

echo "Adding repository payload while replaying source boot settings..."
xorriso \
  -indev "$base_iso" \
  -outdev "$output_iso" \
  -map "$repo_root/catalog" /Aidroid_Overlay/catalog \
  -map "$repo_root/overlays" /Aidroid_Overlay/overlays \
  -map "$repo_root/ai-shell" /Aidroid_Overlay/ai-shell \
  -boot_image any replay \
  -commit

if [[ ! -s "$output_iso" ]]; then
  echo "xorriso did not create a non-empty output ISO." >&2
  exit 1
fi

echo "Checking packaged ISO..."
xorriso -indev "$output_iso" -ls /Aidroid_Overlay
xorriso -indev "$output_iso" -report_el_torito plain
echo "Created: $output_iso"
