# Aidroid 1.0 — PC / x86

Aidroid is an experimental Android-x86 9.0-r2 live-ISO modification for x86_64
PCs. It does not download AOSP or bundle model weights or third-party drivers.

## Download

[Download the Aidroid 1.0 x86 Live ISO](https://github.com/O2Printer/aidroid-os/releases/download/aidroid-1.0-x86-20261209/aidroid-1.0-x86.iso)
or [download its SHA-256 file](https://github.com/O2Printer/aidroid-os/releases/download/aidroid-1.0-x86-20261209/aidroid-1.0-x86.iso.sha256).

SHA-256: `6dc1c115bab976aa0787f859a583930016188694abe6d546580b4cd06deea019`

## Repository layout

- `.github/workflows/` — separate overlay-only GitHub Actions build; it does
  not produce the modified Android system image described below.
- `workflows/` — Android init hook and prepared-image ISO packager.
- `overlays/` — boot-time diagnostics and supplied boot icons.
- `catalog/` — pinned model catalog and driver inventory metadata.
- `ai-shell/` — low-footprint Android HOME app source and model selector.

## Package the modified Android-x86 image

The image preparation uses the official `android-x86_64-9.0-r2.iso`, a
mounted `system.img`, a signed `AidroidShell.apk`, and an Android NDK-built
`llama-server` and `aidroid-broker`. The packager expects the image at
`build_tmp/system-wrapper/system.img` mounted read-write at `system_mount`, the
APK at `build_tmp/AidroidShell.apk`, and the Bionic server staged at
`build_tmp/aidroid-tools/llama-server`, with the Android 9 broker at
`build_tmp/aidroid-tools/aidroid-broker`. `llvm-strip` must be available on
`PATH`. Build the broker with NDK r26d by setting `ANDROID_NDK_HOME` and
running:

```sh
ANDROID_NDK_HOME=/path/to/android-ndk-r26d bash workflows/build-android-broker.sh
```

With the other prerequisites in place, package the ISO:

```sh
bash workflows/package-aidroid-iso.sh
```

The script updates the mounted Android system, removes selected bundled apps,
unmounts it, rebuilds `system.sfs`, and uses xorriso to replay the original
BIOS/UEFI boot metadata into `iso_out/aidroid-1.0-x86.iso`. It refuses to
write a partial ISO over the final output: it builds and validates a temporary
image first, then replaces the prior generated ISO. This is a Live ISO; do not
select an installer to test it.

For a Ventoy test, copy the ISO (without extracting it) to the USB data
partition. Optionally create an `Aidroid_Data` folder at the partition root to
hold the hardware manifest and downloaded models. Select the ISO from Ventoy
and boot the Live entry; the Aidroid boot menus omit disk-install choices.

## Model catalog

`ai-shell/model_manager.py` selects a GGUF by detected RAM and verifies its
SHA-256 and exact size before atomically saving it. Downloads are opt-in:

```sh
python3 ai-shell/model_manager.py --catalog catalog/models.json --output-dir models
python3 ai-shell/model_manager.py --catalog catalog/models.json --output-dir models --download
```

The first command only reports the selected model. Catalog entries point to
immutable Hugging Face revisions. These GGUF quantizations are community-made
by bartowski, not publisher-signed model binaries; verify the upstream model
license and usage terms before use. The smallest pinned file is about 105 MB,
not the 85 MB estimate in the original work map.

## Validation

```sh
python3 -m unittest discover -s tests -v
python3 -m py_compile ai-shell/model_manager.py
```

## Limitations

This is an experimental x86_64 image, not a guarantee of compatibility with
every PC; 32-bit-only CPUs are unsupported. Open Wi-Fi is not joined
automatically. The limited root broker accepts only `read_manifest`,
read-only `refresh_wifi`, and user-confirmed `apply_zram` requests from the
AidroidShell package UID; it does not install or load drivers. Unbound-device
entries in the Ventoy manifest are suggestions only. Android SELinux access to
the broker socket has not been verified. Physical Ventoy boot, 2 GB hardware
performance, and the 350 MB idle-memory goal require testing on real machines
and are not claimed here. The 2 GB QEMU test reached the Live menu, but its
display remained black after selecting Live on both the modified image and
untouched base ISO. Thus QEMU did not verify Android desktop startup; a
physical boot test is still needed.
