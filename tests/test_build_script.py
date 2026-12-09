import os
import subprocess
import tempfile
import unittest
from pathlib import Path


class IsoBuildScriptTests(unittest.TestCase):
    def setUp(self):
        self.temp_dir = tempfile.TemporaryDirectory()
        self.root = Path(self.temp_dir.name)
        self.bin_dir = self.root / "bin"
        self.bin_dir.mkdir()
        self.log_path = self.root / "xorriso.log"
        self.base_iso = self.root / "base.iso"
        self.base_iso.write_bytes(b"fixture")
        self.output_iso = self.root / "aidroid.iso"
        self.fake_xorriso = self.bin_dir / "xorriso"
        self.fake_xorriso.write_text(
            """#!/usr/bin/env bash
set -euo pipefail
printf '%s\\n' "$*" >> "$XR_LOG"
case " $* " in
  *" -report_el_torito plain "*)
    if [[ "${FAKE_NO_BOOT:-0}" == 0 ]]; then
      echo "El Torito boot catalog"
    fi
    ;;
esac
previous=""
for argument in "$@"; do
  if [[ "$previous" == "-outdev" ]]; then
    printf 'fixture' > "$argument"
  fi
  previous="$argument"
done
""",
            encoding="utf-8",
        )
        self.fake_xorriso.chmod(0o755)
        self.script = Path(__file__).parents[1] / "workflows" / "build-x86.sh"
        self.env = os.environ.copy()
        self.env["PATH"] = f"{self.bin_dir}{os.pathsep}{self.env['PATH']}"
        self.env["XR_LOG"] = str(self.log_path)

    def tearDown(self):
        self.temp_dir.cleanup()

    def run_build(self, extra_env=None):
        env = self.env.copy()
        if extra_env:
            env.update(extra_env)
        return subprocess.run(
            ["bash", str(self.script), str(self.base_iso), str(self.output_iso)],
            capture_output=True,
            text=True,
            env=env,
            check=False,
        )

    def test_build_replays_boot_metadata_and_maps_payload(self):
        result = self.run_build()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue(self.output_iso.is_file())
        invocations = self.log_path.read_text(encoding="utf-8")
        self.assertIn("-boot_image any replay", invocations)
        self.assertIn("/Aidroid_Overlay/catalog", invocations)
        self.assertIn("/Aidroid_Overlay/overlays", invocations)
        self.assertIn("/Aidroid_Overlay/ai-shell", invocations)

    def test_build_rejects_source_without_boot_metadata(self):
        result = self.run_build({"FAKE_NO_BOOT": "1"})
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("no detectable El Torito", result.stderr)
        self.assertFalse(self.output_iso.exists())

    def test_build_refuses_to_overwrite_existing_output(self):
        self.output_iso.write_bytes(b"keep")
        result = self.run_build()
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(self.output_iso.read_bytes(), b"keep")
        self.assertFalse(self.log_path.exists())


if __name__ == "__main__":
    unittest.main()
