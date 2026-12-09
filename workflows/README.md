# ISO packaging

`build-x86.yml` is deliberately manual: a caller must choose a base ISO and
provide its SHA-256. No large third-party image is stored in this repository.
The workflow accepts HTTPS URLs only, limits the download to 4 GiB, and checks
the digest before invoking `build-x86.sh`.

The script maps the catalogs, overlays, and AI-Shell source into the ISO root
at `/Aidroid_Overlay/` and asks xorriso to replay the source image's boot
settings. It refuses to overwrite either the base image or an existing output.
The source must contain El Torito boot metadata. Replaying metadata preserves
the source's boot configuration; it does not add BIOS or UEFI boot support
that the source does not already have.

This is packaging scaffolding, not an Android system-image customization
pipeline. The payload is not installed or started by Android. Before claiming
a bootable Aidroid release, add and test a base-specific system/initrd
integration step and verify the resulting image in BIOS and UEFI environments.
