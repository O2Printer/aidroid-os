import hashlib
import importlib.util
import io
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch


def load_manager():
    manager_path = Path(__file__).parents[1] / "ai-shell" / "model_manager.py"
    spec = importlib.util.spec_from_file_location("aidroid_model_manager", manager_path)
    if spec is None or spec.loader is None:
        raise RuntimeError(f"Unable to load model manager from {manager_path}")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class ModelManagerTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.manager = load_manager()
        cls.catalog_path = Path(__file__).parents[1] / "catalog" / "models.json"

    def test_repository_catalog_selects_expected_tier(self):
        models = self.manager.load_catalog(self.catalog_path)
        self.assertEqual(
            self.manager.select_model(models, 2048)["id"],
            "smollm2-135m-q4-k-m",
        )
        self.assertEqual(
            self.manager.select_model(models, 4096)["id"],
            "qwen2.5-0.5b-q4-k-m",
        )
        self.assertEqual(
            self.manager.select_model(models, 8192)["id"],
            "qwen2.5-1.5b-q4-k-m",
        )

    def test_no_model_is_selected_below_minimum_ram(self):
        models = self.manager.load_catalog(self.catalog_path)
        with self.assertRaisesRegex(ValueError, "No catalog model"):
            self.manager.select_model(models, 511)

    def test_catalog_rejects_non_https_download_url(self):
        document = {
            "schema_version": 1,
            "models": [
                {
                    "id": "test",
                    "name": "Test model",
                    "url": "http://example.test/model.gguf",
                    "sha256": "a" * 64,
                    "size_bytes": 10,
                    "minimum_ram_mb": 0,
                }
            ],
        }
        with tempfile.TemporaryDirectory() as directory:
            catalog_path = Path(directory) / "catalog.json"
            catalog_path.write_text(json.dumps(document), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "HTTPS"):
                self.manager.load_catalog(catalog_path)

    def test_catalog_rejects_invalid_digest(self):
        document = {
            "schema_version": 1,
            "models": [
                {
                    "id": "test",
                    "name": "Test model",
                    "url": "https://example.test/model.gguf",
                    "sha256": "not-a-checksum",
                    "size_bytes": 10,
                    "minimum_ram_mb": 0,
                }
            ],
        }
        with tempfile.TemporaryDirectory() as directory:
            catalog_path = Path(directory) / "catalog.json"
            catalog_path.write_text(json.dumps(document), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "SHA-256"):
                self.manager.load_catalog(catalog_path)

    def test_download_verifies_digest_and_saves_atomically(self):
        payload = b"tiny model"
        model = {
            "url": "https://example.test/tiny.gguf",
            "filename": "tiny.gguf",
            "size_bytes": len(payload),
            "sha256": hashlib.sha256(payload).hexdigest(),
        }
        with tempfile.TemporaryDirectory() as directory:
            with patch.object(self.manager, "urlopen", return_value=io.BytesIO(payload)):
                saved_path = self.manager.download_model(model, Path(directory))
            self.assertEqual(saved_path.read_bytes(), payload)

    def test_download_rejects_digest_mismatch_and_keeps_old_file(self):
        payload = b"untrusted bytes"
        model = {
            "url": "https://example.test/tiny.gguf",
            "filename": "tiny.gguf",
            "size_bytes": len(payload),
            "sha256": "a" * 64,
        }
        with tempfile.TemporaryDirectory() as directory:
            old_path = Path(directory) / "tiny.gguf"
            old_path.write_bytes(b"old file")
            with patch.object(self.manager, "urlopen", return_value=io.BytesIO(payload)):
                with self.assertRaisesRegex(ValueError, "SHA-256"):
                    self.manager.download_model(model, Path(directory))
            self.assertEqual(old_path.read_bytes(), b"old file")

    def test_download_rejects_bytes_above_catalog_size(self):
        model = {
            "url": "https://example.test/tiny.gguf",
            "filename": "tiny.gguf",
            "size_bytes": 3,
            "sha256": "a" * 64,
        }
        with tempfile.TemporaryDirectory() as directory:
            with patch.object(self.manager, "urlopen", return_value=io.BytesIO(b"four")):
                with self.assertRaisesRegex(ValueError, "exceeds its catalog size"):
                    self.manager.download_model(model, Path(directory))


if __name__ == "__main__":
    unittest.main()
