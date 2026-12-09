#!/usr/bin/env python3
"""Select and optionally download a checksum-pinned GGUF model."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import sys
import tempfile
from pathlib import Path
from typing import Any
from urllib.error import URLError
from urllib.parse import urlparse
from urllib.request import urlopen

CHUNK_SIZE = 1024 * 1024
DOWNLOAD_TIMEOUT_SECONDS = 60
SHA256_PATTERN = re.compile(r"^[0-9a-f]{64}$")


def load_catalog(path: Path) -> list[dict[str, Any]]:
    with path.open(encoding="utf-8") as catalog_file:
        document = json.load(catalog_file)
    if not isinstance(document, dict) or document.get("schema_version") != 1:
        raise ValueError("Unsupported model catalog schema.")
    models = document.get("models")
    if not isinstance(models, list) or not models:
        raise ValueError("Model catalog must contain at least one model.")

    seen_ids: set[str] = set()
    for model in models:
        if not isinstance(model, dict):
            raise ValueError("Each model entry must be an object.")
        model_id = model.get("id")
        name = model.get("name")
        filename = model.get("filename") or Path(urlparse(str(model.get("url", ""))).path).name
        url = model.get("url")
        digest = model.get("sha256")
        size = model.get("size_bytes")
        minimum_ram = model.get("minimum_ram_mb")

        if not isinstance(model_id, str) or not model_id or model_id in seen_ids:
            raise ValueError("Model IDs must be unique non-empty strings.")
        seen_ids.add(model_id)
        if not isinstance(name, str) or not name:
            raise ValueError(f"Model {model_id} must have a non-empty name.")
        if not isinstance(filename, str) or not filename or Path(filename).name != filename:
            raise ValueError(f"Invalid filename for model {model_id}.")
        parsed_url = urlparse(url) if isinstance(url, str) else None
        if parsed_url is None or parsed_url.scheme != "https" or not parsed_url.netloc:
            raise ValueError(f"Model {model_id} must have an HTTPS download URL.")
        if not isinstance(digest, str) or not SHA256_PATTERN.fullmatch(digest):
            raise ValueError(f"Model {model_id} must have a lowercase SHA-256 checksum.")
        if not isinstance(size, int) or isinstance(size, bool) or size <= 0:
            raise ValueError(f"Model {model_id} must have a positive size_bytes value.")
        if (
            not isinstance(minimum_ram, int)
            or isinstance(minimum_ram, bool)
            or minimum_ram < 0
        ):
            raise ValueError(f"Model {model_id} must have a non-negative minimum_ram_mb.")
        model["filename"] = filename

    return sorted(models, key=lambda model: model["minimum_ram_mb"])


def select_model(models: list[dict[str, Any]], ram_mb: int) -> dict[str, Any]:
    if ram_mb < 0:
        raise ValueError("RAM size must not be negative.")
    eligible = [model for model in models if model["minimum_ram_mb"] <= ram_mb]
    if not eligible:
        raise ValueError(f"No catalog model supports {ram_mb} MB of RAM.")
    return eligible[-1]


def detected_ram_mb() -> int:
    page_size = os.sysconf("SC_PAGE_SIZE")
    page_count = os.sysconf("SC_PHYS_PAGES")
    return page_size * page_count // (1024 * 1024)


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as model_file:
        for chunk in iter(lambda: model_file.read(CHUNK_SIZE), b""):
            digest.update(chunk)
    return digest.hexdigest()


def download_model(model: dict[str, Any], output_dir: Path) -> Path:
    output_dir.mkdir(parents=True, exist_ok=True)
    destination = output_dir / model["filename"]
    expected_size = model["size_bytes"]
    expected_digest = model["sha256"]

    if destination.exists():
        if destination.stat().st_size == expected_size and sha256_file(destination) == expected_digest:
            return destination

    temporary_path: Path | None = None
    try:
        with tempfile.NamedTemporaryFile(
            mode="wb", prefix=f".{destination.name}.", dir=output_dir, delete=False
        ) as temporary_file:
            temporary_path = Path(temporary_file.name)
            digest = hashlib.sha256()
            bytes_written = 0
            with urlopen(model["url"], timeout=DOWNLOAD_TIMEOUT_SECONDS) as response:
                while chunk := response.read(CHUNK_SIZE):
                    bytes_written += len(chunk)
                    if bytes_written > expected_size:
                        raise ValueError("Downloaded model exceeds its catalog size.")
                    digest.update(chunk)
                    temporary_file.write(chunk)
            if bytes_written != expected_size:
                raise ValueError(
                    f"Downloaded model has {bytes_written} bytes; expected {expected_size}."
                )
            if digest.hexdigest() != expected_digest:
                raise ValueError("Downloaded model SHA-256 does not match the catalog.")
        os.replace(temporary_path, destination)
        return destination
    finally:
        if temporary_path is not None:
            temporary_path.unlink(missing_ok=True)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--catalog", type=Path, default=Path("catalog/models.json"))
    parser.add_argument("--output-dir", type=Path, default=Path("models"))
    parser.add_argument("--ram-mb", type=int, help="Override detected system RAM.")
    parser.add_argument(
        "--download",
        action="store_true",
        help="Download the selected model and verify its size and SHA-256.",
    )
    args = parser.parse_args()

    try:
        models = load_catalog(args.catalog)
        ram_mb = args.ram_mb if args.ram_mb is not None else detected_ram_mb()
        model = select_model(models, ram_mb)
        print(f"Selected: {model['name']} ({model['size_bytes']} bytes; {ram_mb} MB RAM)")
        if args.download:
            path = download_model(model, args.output_dir)
            print(f"Verified model saved to: {path}")
        else:
            print("No download started. Pass --download to opt in.")
        return 0
    except (OSError, ValueError, json.JSONDecodeError, URLError) as error:
        print(f"Model manager error: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
