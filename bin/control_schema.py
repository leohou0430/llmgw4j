"""Integrity objects required by each supported control-database migration."""
import hashlib
import struct

MAX_SCHEMA_VERSION = 17


def validate_integrity_objects(connection, schema):
    tables = {row[0] for row in connection.execute("SELECT name FROM sqlite_master WHERE type='table'")}
    if schema >= 14 and "billing_terminal_evidence" not in tables:
        return "V14 schema lacks terminal recovery evidence table billing_terminal_evidence"
    if schema >= 15:
        triggers = {row[0] for row in connection.execute("SELECT name FROM sqlite_master WHERE type='trigger'")}
        required = {"token_usage_insert", "token_usage_update", "token_usage_delete"}
        if "token_usage_total" not in tables or not required <= triggers:
            return "V15 schema lacks transactional token usage totals or triggers"
    if schema >= 16:
        columns = {row[1] for row in connection.execute("PRAGMA table_info(billing_archive_watermark)")}
        if "digest_version" not in columns:
            return "V16 schema lacks archive digest_version"
        problem = validate_archive_digest(connection)
        if problem:
            return problem
    if schema >= 17 and "approval_execution" not in tables:
        return "V17 schema lacks approval_execution"
    return None


def validate_archive_digest(connection):
    mark = connection.execute("SELECT high_water_mark,digest,archived_count,digest_version"
                              " FROM billing_archive_watermark WHERE id=1").fetchone()
    digest = hashlib.sha256(b"llmgw-billing-archive-v2\n")
    count = high_water = 0
    for row in connection.execute(
            "SELECT id,tenant_id,project_id,model,price_version,amount_nano,status,created_at,"
            "settled_at,settled_nano,reason,operator_id,archived_at FROM billing_reservation_archive ORDER BY id"):
        count += 1
        high_water = max(high_water, row[8] if row[8] is not None else row[7])
        for value in row:
            encoded = None if value is None else str(value).encode("utf-8")
            digest.update(struct.pack(">i", -1 if encoded is None else len(encoded)))
            if encoded is not None:
                digest.update(encoded)
    if mark is None:
        return "archive rows lack integrity watermark" if count else None
    if mark[3] != 2 or mark[0] != high_water or mark[2] != count or mark[1] != digest.hexdigest():
        return "archive digest or watermark mismatch"
    return None
