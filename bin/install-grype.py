#!/usr/bin/env python3
"""Install the pinned Grype release into an explicitly supplied local directory."""

import argparse
import hashlib
import io
import json
from pathlib import Path
import platform
import tarfile
import urllib.request

VERSION = "0.122.1"


def extract_grype(payload, checksum, destination):
    if hashlib.sha256(payload).hexdigest() != checksum:
        raise ValueError("Grype archive checksum mismatch")
    with tarfile.open(fileobj=io.BytesIO(payload), mode="r:gz") as archive:
        matches = [entry for entry in archive.getmembers() if entry.name == "grype" and entry.isfile()]
        if len(matches) != 1:
            raise ValueError("archive must contain exactly one regular grype binary")
        binary = archive.extractfile(matches[0]).read()
    with destination.open("xb") as stream:
        stream.write(binary)
    destination.chmod(0o755)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--dir", required=True, type=Path)
    args = parser.parse_args()
    os_name = platform.system().lower()
    arch = {"x86_64": "amd64", "aarch64": "arm64", "arm64": "arm64"}.get(platform.machine())
    if os_name not in {"linux", "darwin"} or arch is None:
        parser.error("install Grype manually on this platform and supply --grype to the audit command")
    args.dir.mkdir(parents=True, exist_ok=True)
    destination = args.dir / "grype"
    if destination.exists() or destination.is_symlink():
        parser.error("destination already exists; choose a new directory")
    base = f"https://github.com/anchore/grype/releases/download/v{VERSION}/"
    name = f"grype_{VERSION}_{os_name}_{arch}.tar.gz"
    checksums = urllib.request.urlopen(base + f"grype_{VERSION}_checksums.txt", timeout=60).read().decode()
    expected = [line.split()[0] for line in checksums.splitlines() if line.split()[-1].lstrip("*") == name]
    if len(expected) != 1:
        raise ValueError("release checksum entry missing or ambiguous")
    payload = urllib.request.urlopen(base + name, timeout=180).read()
    extract_grype(payload, expected[0], destination)
    record = {"tool": "grype", "version": VERSION, "url": base + name, "archive_sha256": expected[0],
              "binary_sha256": hashlib.sha256(destination.read_bytes()).hexdigest()}
    (args.dir / "grype-install.json").write_text(json.dumps(record, indent=2) + "\n")
    print(destination)


if __name__ == "__main__":
    main()
