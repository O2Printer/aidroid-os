# Android overlay status

This directory is reserved for Android-x86/BlissOS-specific runtime changes.
The current build only packages this directory for inspection; Android does
not load or execute it. Do not treat files placed here as active boot rules
until a selected base image's initrd and system-image layout have been
inspected and an integration test has been added.

Do not add automatic open-Wi-Fi association or unattended kernel-module
installation. Network selection and driver installation need explicit,
reviewed trust and consent controls.
