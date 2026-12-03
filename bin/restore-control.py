#!/usr/bin/env python3
"""Verify a control backup and atomically install it at a new recovery target.

The gateway must start in maintenance after restore. It opens only after the
operator records archive-watermark reconciliation evidence.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import sqlite3
import sys
import tempfile

from control_schema import MAX_SCHEMA_VERSION, validate_integrity_objects
REQUIRED_TABLES = {"billing_account", "billing_recharge", "billing_reservation",
                   "billing_reservation_archive", "billing_archive_watermark"}


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def storage_device(path: Path) -> int:
    return path.stat().st_dev


def refuse(reason: str) -> int:
    print(f"REFUSED: {reason}; restore gate stays closed", file=sys.stderr)
    return 3


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--backup", required=True, help="backup .db produced by backup-control")
    parser.add_argument("--target", required=True, help="new recovery control.db path")
    args = parser.parse_args()

    backup = Path(args.backup)
    target = Path(args.target)
    manifest_path = backup.with_suffix(backup.suffix + ".manifest.json")
    if not backup.is_file() or not manifest_path.is_file():
        return refuse(f"backup or manifest missing: {backup} / {manifest_path}")
    if backup.resolve() == target.resolve() or os.path.lexists(target):
        return refuse("target must be a new path distinct from the backup")
    for path in (backup, target):
        for suffix in ("-wal", "-shm"):
            if os.path.lexists(str(path) + suffix):
                return refuse(f"unexpected SQLite sidecar: {path}{suffix}")
    try:
        manifest = json.loads(manifest_path.read_text())
    except (ValueError, OSError) as failure:
        return refuse(f"manifest unreadable: {failure}")
    if not isinstance(manifest, dict) or manifest.get("file") != backup.name:
        return refuse("manifest does not identify this backup")
    schema = manifest.get("schemaVersion")
    if type(schema) is not int or not 1 <= schema <= MAX_SCHEMA_VERSION:
        return refuse("manifest schemaVersion is missing or unsupported")

    actual = sha256(backup)
    if manifest.get("sha256") != actual:
        return refuse(f"digest mismatch manifest={manifest.get('sha256')} actual={actual}")

    try:
        conn = sqlite3.connect(f"file:{backup}?mode=ro", uri=True, timeout=10)
        try:
            if conn.execute("PRAGMA integrity_check").fetchall() != [("ok",)]:
                return refuse("backup integrity_check failed")
            if conn.execute("PRAGMA foreign_key_check").fetchall():
                return refuse("backup foreign_key_check failed")
            tables = {row[0] for row in conn.execute(
                "SELECT name FROM sqlite_master WHERE type='table'").fetchall()}
            missing = REQUIRED_TABLES - tables
            if missing:
                return refuse(f"backup lacks required tables {sorted(missing)}")
            problem = validate_integrity_objects(conn, schema)
            if problem:
                return refuse(problem)
            versions = conn.execute("SELECT version FROM schema_version").fetchall()
            if len(versions) != 1 or versions[0][0] != schema:
                return refuse("schema_version must contain exactly the manifest schemaVersion")
            watermark = conn.execute(
                "SELECT high_water_mark, digest, archived_count FROM billing_archive_watermark"
                " WHERE id=1").fetchone()
        finally:
            conn.close()
    except sqlite3.Error as failure:
        return refuse(f"backup does not pass SQLite validation: {failure}")

    temporary = None
    temporary_manifest = None
    installed = False
    manifest_installed = False
    final_manifest = target.with_suffix(target.suffix + ".manifest.json")
    try:
        target.parent.mkdir(parents=True, exist_ok=True)
        if storage_device(backup) == storage_device(target.parent):
            return refuse("backup and restore target are on the same storage device;"
                          " configure an independent recovery storage domain")
        descriptor, name = tempfile.mkstemp(prefix=".restore-", dir=target.parent)
        os.close(descriptor)
        temporary = Path(name)
        shutil.copy2(backup, temporary)
        if sha256(temporary) != actual:
            return refuse("temporary restore copy failed digest verification")
        with temporary.open("rb") as handle:
            os.fsync(handle.fileno())
        temporary_manifest = temporary.with_suffix(".manifest.json")
        temporary_manifest.write_bytes(manifest_path.read_bytes())
        with temporary_manifest.open("rb") as handle:
            os.fsync(handle.fileno())
        os.link(temporary, target)
        installed = True
        os.link(temporary_manifest, final_manifest)
        manifest_installed = True
        directory_fd = os.open(target.parent, os.O_RDONLY)
        try:
            os.fsync(directory_fd)
        finally:
            os.close(directory_fd)
    except OSError as failure:
        if installed:
            target.unlink(missing_ok=True)
        if manifest_installed:
            final_manifest.unlink(missing_ok=True)
        return refuse(f"could not install verified restore: {failure}")
    finally:
        if temporary is not None:
            temporary.unlink(missing_ok=True)
        if temporary_manifest is not None:
            temporary_manifest.unlink(missing_ok=True)

    print(json.dumps({"restored": str(target), "sha256": actual, "schemaVersion": schema,
                      "archiveWatermark": {"highWaterMark": watermark[0],
                                           "digest": watermark[1],
                                           "archivedCount": watermark[2]} if watermark else None,
                      "nextStep": "start gateway in maintenance; record reconciliation"
                                  " evidence; open the recovery gate"}))
    return 0


if __name__ == "__main__":
    sys.exit(main())
