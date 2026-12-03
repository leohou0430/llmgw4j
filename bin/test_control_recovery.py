#!/usr/bin/env python3
import hashlib
import importlib.util
import io
import json
from contextlib import closing, redirect_stderr, redirect_stdout
from pathlib import Path
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

ROOT = Path(__file__).resolve().parents[1]
BACKUP = ROOT / "bin" / "backup-control.py"
RESTORE = ROOT / "bin" / "restore-control.py"
TABLES = {
    "billing_account", "billing_recharge", "billing_reservation",
    "billing_reservation_archive", "billing_archive_watermark", "billing_terminal_evidence",
}


def database(path: Path, version: int = 14) -> None:
    with closing(sqlite3.connect(path)) as conn, conn:
        conn.execute("CREATE TABLE schema_version (version INTEGER NOT NULL)")
        conn.execute("INSERT INTO schema_version VALUES (?)", (version,))
        for table in TABLES:
            if table == "billing_archive_watermark":
                conn.execute("CREATE TABLE billing_archive_watermark ("
                             "id INTEGER PRIMARY KEY, high_water_mark INTEGER, digest TEXT, archived_count INTEGER)")
            else:
                conn.execute(f"CREATE TABLE {table} (id INTEGER PRIMARY KEY)")
        conn.execute("INSERT INTO billing_archive_watermark VALUES (1, 42, 'digest', 3)")


def manifest_for(path: Path, schema: int = 14) -> Path:
    manifest = path.with_suffix(path.suffix + ".manifest.json")
    manifest.write_text(json.dumps({
        "file": path.name,
        "sha256": hashlib.sha256(path.read_bytes()).hexdigest(),
        "createdAtEpochMs": 1,
        "schemaVersion": schema,
    }))
    return manifest


class ControlRecoveryTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="llmgw-restore-test-")
        self.root = Path(self.temp.name)
        self.backup = self.root / "backup.db"
        database(self.backup)
        self.manifest = manifest_for(self.backup)

    def tearDown(self):
        self.temp.cleanup()

    def restore(self, target: Path, expected: int = 0):
        return subprocess.run(
            [sys.executable, str(RESTORE), "--backup", str(self.backup), "--target", str(target)],
            capture_output=True, text=True,
        )

    def test_verified_restore_preserves_watermark_and_manifest(self):
        target = self.root / "recovery" / "control.db"
        spec = importlib.util.spec_from_file_location("restore_control", RESTORE)
        restore_control = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(restore_control)
        stdout = io.StringIO()
        with mock.patch.object(sys, "argv", [str(RESTORE), "--backup", str(self.backup),
                                             "--target", str(target)]), \
                mock.patch.object(restore_control, "storage_device", side_effect=[1, 2]), \
                redirect_stdout(stdout):
            self.assertEqual(0, restore_control.main())
        report = json.loads(stdout.getvalue())
        self.assertEqual(42, report["archiveWatermark"]["highWaterMark"])
        self.assertEqual("digest", report["archiveWatermark"]["digest"])
        self.assertEqual(3, report["archiveWatermark"]["archivedCount"])
        self.assertEqual(self.manifest.read_text(), target.with_suffix(".db.manifest.json").read_text())

    def test_same_device_restore_is_refused_without_touching_target(self):
        target = self.root / "control.db"
        target.write_bytes(b"keep me")
        spec = importlib.util.spec_from_file_location("restore_control", RESTORE)
        restore_control = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(restore_control)
        real_lexists = restore_control.os.path.lexists

        # Bypass the new-target guard to exercise the storage-domain gate.
        def lexists(path):
            return False if Path(path) == target else real_lexists(path)

        stderr = io.StringIO()
        with mock.patch.object(sys, "argv", [str(RESTORE), "--backup", str(self.backup),
                                             "--target", str(target)]), \
                mock.patch.object(restore_control.os.path, "lexists", side_effect=lexists), \
                mock.patch.object(restore_control, "storage_device", return_value=1), \
                mock.patch.object(restore_control.tempfile, "mkstemp",
                                  wraps=restore_control.tempfile.mkstemp) as mkstemp, \
                redirect_stderr(stderr):
            self.assertEqual(3, restore_control.main())
        self.assertIn("same storage device", stderr.getvalue())
        self.assertEqual(b"keep me", target.read_bytes())
        mkstemp.assert_not_called()

    def test_digest_mismatch_does_not_create_target(self):
        self.backup.write_bytes(self.backup.read_bytes() + b"tampered")
        target = self.root / "control.db"
        result = self.restore(target)
        self.assertEqual(3, result.returncode)
        self.assertFalse(target.exists())

    def test_same_path_and_existing_target_are_refused(self):
        self.assertEqual(3, self.restore(self.backup).returncode)
        target = self.root / "control.db"
        target.write_bytes(b"keep me")
        self.assertEqual(3, self.restore(target).returncode)
        self.assertEqual(b"keep me", target.read_bytes())

    def test_sidecars_are_refused(self):
        for path in (self.backup, self.root / "control.db"):
            sidecar = Path(str(path) + ("-wal" if path == self.backup else "-shm"))
            sidecar.write_bytes(b"unexpected")
            target = self.root / "control.db"
            result = self.restore(target)
            self.assertEqual(3, result.returncode)
            self.assertFalse(target.exists())
            sidecar.unlink()

    def test_integrity_and_foreign_key_failures_are_refused(self):
        original = self.backup.read_bytes()
        self.manifest.unlink()
        with closing(sqlite3.connect(self.backup)) as conn, conn:
            conn.execute("CREATE TABLE parent (id INTEGER PRIMARY KEY)")
            conn.execute("CREATE TABLE child (parent_id INTEGER REFERENCES parent(id))")
            conn.execute("INSERT INTO child VALUES (99)")
        self.manifest = manifest_for(self.backup)
        target = self.root / "control.db"
        self.assertEqual(3, self.restore(target).returncode)
        self.assertFalse(target.exists())
        self.backup.write_bytes(original)
        self.manifest = manifest_for(self.backup)
        with closing(sqlite3.connect(self.backup)) as conn, conn:
            conn.execute("PRAGMA writable_schema=ON")
            conn.execute("UPDATE sqlite_master SET sql='broken schema' WHERE name='billing_account'")
            conn.execute("PRAGMA writable_schema=OFF")
        self.manifest = manifest_for(self.backup)
        self.assertEqual(3, self.restore(target).returncode)
        self.assertFalse(target.exists())

    def test_schema_must_be_single_supported_and_match_manifest(self):
        original = self.backup.read_bytes()
        for version in (0, 18):
            with closing(sqlite3.connect(self.backup)) as conn, conn:
                conn.execute("DELETE FROM schema_version")
                conn.execute("INSERT INTO schema_version VALUES (?)", (version,))
            self.manifest = manifest_for(self.backup, version)
            target = self.root / f"control-{version}.db"
            self.assertEqual(3, self.restore(target).returncode)
            self.assertFalse(target.exists())
        self.backup.write_bytes(original)
        self.manifest = manifest_for(self.backup, 12)
        target = self.root / "mismatch.db"
        self.assertEqual(3, self.restore(target).returncode)
        self.assertFalse(target.exists())
        with closing(sqlite3.connect(self.backup)) as conn, conn:
            conn.execute("INSERT INTO schema_version VALUES (14)")
        self.manifest = manifest_for(self.backup)
        self.assertEqual(3, self.restore(target).returncode)
        self.assertFalse(target.exists())

    def test_v14_restore_requires_terminal_recovery_evidence_table(self):
        with closing(sqlite3.connect(self.backup)) as conn, conn:
            conn.execute("DROP TABLE billing_terminal_evidence")
        self.manifest = manifest_for(self.backup)
        target = self.root / "missing-evidence.db"
        result = self.restore(target)
        self.assertEqual(3, result.returncode)
        self.assertIn("terminal recovery evidence", result.stderr)
        self.assertFalse(target.exists())

    def test_current_schema_can_be_restored_and_requires_new_integrity_objects(self):
        with closing(sqlite3.connect(self.backup)) as conn, conn:
            conn.execute("UPDATE schema_version SET version=17")
            conn.execute("CREATE TABLE token_usage_total (id INTEGER PRIMARY KEY)")
            conn.execute("CREATE TABLE token_reservation (id INTEGER PRIMARY KEY)")
            for name, event in (("token_usage_insert", "INSERT"), ("token_usage_update", "UPDATE"), ("token_usage_delete", "DELETE")):
                conn.execute(f"CREATE TRIGGER {name} AFTER {event} ON token_reservation BEGIN SELECT 1; END")
            conn.execute("ALTER TABLE billing_archive_watermark ADD COLUMN digest_version INTEGER NOT NULL DEFAULT 2")
            conn.execute("DELETE FROM billing_archive_watermark")
            conn.execute("DROP TABLE billing_reservation_archive")
            conn.execute("CREATE TABLE billing_reservation_archive (id TEXT,tenant_id TEXT,project_id TEXT,model TEXT,price_version INTEGER,amount_nano INTEGER,status TEXT,created_at INTEGER,settled_at INTEGER,settled_nano INTEGER,reason TEXT,operator_id TEXT,archived_at INTEGER)")
            conn.execute("CREATE TABLE approval_execution (id INTEGER PRIMARY KEY)")
        self.manifest = manifest_for(self.backup, 17)
        spec = importlib.util.spec_from_file_location("restore_control_current", RESTORE)
        restore_control = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(restore_control)
        target = self.root / "current-recovery" / "control.db"
        with mock.patch.object(sys, "argv", [str(RESTORE), "--backup", str(self.backup), "--target", str(target)]), \
                mock.patch.object(restore_control, "storage_device", side_effect=[1, 2]), redirect_stdout(io.StringIO()):
            self.assertEqual(0, restore_control.main())
        self.assertTrue(target.is_file())
        with closing(sqlite3.connect(self.backup)) as conn, conn:
            conn.execute("DROP TRIGGER token_usage_insert")
        self.manifest = manifest_for(self.backup, 17)
        result = self.restore(self.root / "missing-totals-trigger.db")
        self.assertEqual(3, result.returncode)
        self.assertIn("token usage", result.stderr)

    def test_java_archive_encoding_golden_and_tampering(self):
        from control_schema import validate_archive_digest
        with closing(sqlite3.connect(":memory:")) as conn, conn:
            conn.execute("CREATE TABLE billing_archive_watermark (id INTEGER PRIMARY KEY,high_water_mark INTEGER,digest TEXT,archived_count INTEGER,digest_version INTEGER)")
            conn.execute("CREATE TABLE billing_reservation_archive (id TEXT,tenant_id TEXT,project_id TEXT,model TEXT,price_version INTEGER,amount_nano INTEGER,status TEXT,created_at INTEGER,settled_at INTEGER,settled_nano INTEGER,reason TEXT,operator_id TEXT,archived_at INTEGER)")
            conn.execute("INSERT INTO billing_reservation_archive VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)", ["r|1\n", "租户", "project", "m", 1, 2000, "released", 10, None, None, None, "", 20])
            conn.execute("INSERT INTO billing_archive_watermark VALUES(1,10,?,1,2)", ["5d1e41dee41742e4663f61e3fda3e180f6bbeef85cefe3c982085df8cf738894"])
            self.assertIsNone(validate_archive_digest(conn))
            conn.execute("UPDATE billing_reservation_archive SET project_id='other'")
            self.assertEqual("archive digest or watermark mismatch", validate_archive_digest(conn))

    def test_backup_refuses_the_source_directory(self):
        source = self.root / "source" / "control.db"
        source.parent.mkdir()
        database(source)
        result = subprocess.run(
            [sys.executable, str(BACKUP), "--db", str(source), "--target", str(source.parent)],
            capture_output=True, text=True,
        )
        self.assertEqual(3, result.returncode)
        self.assertIn("REFUSED", result.stderr)

    def test_backup_refuses_another_directory_on_the_same_device(self):
        source = self.root / "source" / "control.db"
        source.parent.mkdir()
        database(source)
        target = self.root / "same-device-backups"
        result = subprocess.run(
            [sys.executable, str(BACKUP), "--db", str(source), "--target", str(target)],
            capture_output=True, text=True,
        )
        self.assertEqual(3, result.returncode)
        self.assertIn("same storage device", result.stderr)
        self.assertFalse(list(target.glob("control-*.db")))

    def test_backup_refuses_incomplete_v14_schema(self):
        source = self.root / "source" / "control.db"
        source.parent.mkdir()
        database(source)
        with closing(sqlite3.connect(source)) as conn, conn:
            conn.execute("DROP TABLE billing_terminal_evidence")
        target = self.root / "independent" / "backups"
        spec = importlib.util.spec_from_file_location("backup_control", BACKUP)
        backup_control = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(backup_control)
        stderr = io.StringIO()
        with mock.patch.object(sys, "argv", [str(BACKUP), "--db", str(source), "--target", str(target)]), \
                mock.patch.object(backup_control, "storage_device", side_effect=[1, 2]), \
                redirect_stderr(stderr):
            self.assertEqual(3, backup_control.main())
        self.assertIn("billing_terminal_evidence", stderr.getvalue())
        self.assertFalse(list(target.glob("control-*.db")))

    def test_backup_manifest_records_schema(self):
        source = self.root / "source" / "control.db"
        source.parent.mkdir()
        database(source)
        target = self.root / "independent" / "backups"
        spec = importlib.util.spec_from_file_location("backup_control", BACKUP)
        backup_control = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(backup_control)
        stdout = io.StringIO()
        with mock.patch.object(sys, "argv", [str(BACKUP), "--db", str(source), "--target", str(target)]), \
                mock.patch.object(backup_control, "storage_device", side_effect=[1, 2]), \
                redirect_stdout(stdout):
            self.assertEqual(0, backup_control.main())
        report = json.loads(stdout.getvalue())
        manifest = json.loads(Path(report["manifest"]).read_text())
        self.assertEqual(14, manifest["schemaVersion"])


if __name__ == "__main__":
    unittest.main()
