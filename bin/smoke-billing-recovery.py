#!/usr/bin/env python3
"""Task-9 disaster-recovery rehearsal: live gateway -> settle traffic -> stop ->
online backup (backup-control.py) -> tamper-refusal -> verified restore to an
INDEPENDENT target (restore-control.py) -> ledger/watermark consistency ->
timing budget (recovery point <= 1h, total <= 4h). The restored process starts
in maintenance and opens only through the audited platform-admin HTTP endpoint.

JAR selection: LLMGW_TEST_JAR pins the jar under test.
"""
import argparse
from contextlib import ExitStack, closing
import hashlib
import http.cookiejar
import json
import os
from pathlib import Path
import shutil
import socket
import sqlite3
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.request

ROOT = Path(__file__).resolve().parents[1]
MODEL = "gemini-2.0-flash"
RECHARGE = 10_000_000

checks = []


def check(name, ok, detail=""):
    checks.append((name, ok, detail))
    print(("PASS " if ok else "FAIL ") + name + (f" :: {detail}" if detail else ""))


def port():
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        return listener.getsockname()[1]


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--binary", action="store_true")
    parser.add_argument("--engine", choices=["webflux", "vt"], default="vt")
    parser.add_argument("--backup-dir", default=os.environ.get("LLMGW_BACKUP_DIR"),
                        help="existing parent directory on a different storage device")
    parser.add_argument("--restart-only", action="store_true",
                        help="test in-place restart without testing backup or restore")
    args = parser.parse_args()
    jar = Path(os.environ.get("LLMGW_TEST_JAR")
               or ROOT / "llmgw-app/target/llmgw-app.jar")
    if not jar.exists():
        raise SystemExit(f"jar not found: {jar}; build llmgw-app first or set LLMGW_TEST_JAR")

    if not args.restart_only:
        if not args.backup_dir:
            parser.error("--backup-dir or LLMGW_BACKUP_DIR must name an independent backup storage domain")
        backup_parent = Path(args.backup_dir).resolve()
        backup_parent.mkdir(parents=True, exist_ok=True)

    started = time.time()
    with ExitStack() as stack:
        folder = stack.enter_context(tempfile.TemporaryDirectory(prefix="llmgw-recovery-"))
        root = Path(folder)
        if not args.restart_only:
            if root.stat().st_dev == backup_parent.stat().st_dev:
                print(f"FAIL backup directory must be on another storage device: {backup_parent}", file=sys.stderr)
                return 3
            backup_dir = Path(stack.enter_context(
                tempfile.TemporaryDirectory(prefix="llmgw-recovery-backup-", dir=backup_parent)))
        work = root / "live"
        work.mkdir()
        live_db = work / "control.db"
        restore_target = root / "restore" / "control.db"

        # --- Phase 1: live traffic settles into the ledger -------------------
        mock_port = port()
        # Reuse the billing smoke's mock upstream shape via a tiny inline server.
        import http.server

        class Gemini(http.server.BaseHTTPRequestHandler):
            def do_POST(self):
                payload = json.dumps({
                    "candidates": [{"content": {"parts": [{"text": "ok"}], "role": "model"},
                                    "finishReason": "STOP"}],
                    "usageMetadata": {"promptTokenCount": 7, "candidatesTokenCount": 4}}).encode()
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)

            def log_message(self, *args):
                pass

        mock = http.server.ThreadingHTTPServer(("127.0.0.1", mock_port), Gemini)
        threading.Thread(target=mock.serve_forever, daemon=True).start()
        gateway_port = port()
        command = (([str(jar)] if args.binary else ["java", "-jar", str(jar)])) + [
            f"--spring.profiles.active={args.engine}", f"--server.port={gateway_port}",
            "--server.address=127.0.0.1", "--gateway.production=false",
            "--gateway.mock.enabled=false", "--gateway.billing.enabled=true",
            f"--gateway.routes[0].target-url=http://127.0.0.1:{mock_port}/mock",
            "--gateway.routes[0].provider=gemini",
            "--gateway.api-keys[0].id=static-smoke",
            "--gateway.api-keys[0].token=static-smoke-key",
            # §9.5.2: billing-enabled gateways require subject attribution; the
            # tenant must match the billing_account seeded below.
            "--gateway.api-keys[0].metadata[llmgw.tenantId]=static-smoke",
            "--gateway.api-keys[0].metadata[llmgw.projectId]=recovery"]
        log = (work / "gateway.log").open("w")
        env = {**os.environ, "LLMGW_CONTROL_DB": str(live_db),
               "LLMGW_ADMIN_USERNAME": "platform",
               "LLMGW_ADMIN_PASSWORD": "recovery-admin-password-2026"}
        process = subprocess.Popen(command, cwd=folder, stdout=log, stderr=subprocess.STDOUT,
                                   env=env)
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        deadline = time.time() + 90
        while time.time() < deadline:
            try:
                socket.create_connection(("127.0.0.1", gateway_port), timeout=1).close()
                break
            except Exception:
                time.sleep(0.5)
        try:
            conn = sqlite3.connect(live_db, timeout=10)
            now = int(time.time() * 1000)
            conn.execute("INSERT OR IGNORE INTO price_version (model, version,"
                         " input_nano_per_million, output_nano_per_million,"
                         " nano_per_image, nano_per_task, nano_per_second, frozen_at)"
                         " VALUES (?,1,1000000,2000000,0,0,0,?)", (MODEL, now))
            conn.execute("INSERT OR IGNORE INTO billing_account (tenant_id, currency,"
                         " balance_nano, overdraft_nano, carry_nano, updated_at)"
                         " VALUES ('static-smoke','CNY',0,0,0,?)", (now,))
            conn.execute("INSERT OR IGNORE INTO billing_recharge (id, tenant_id, amount_nano,"
                         " voucher_no, operator_id, kind, created_at)"
                         " VALUES ('rcg-1','static-smoke',?,?, 'ops','recharge',?)",
                         (RECHARGE, "V-REC", now))
            conn.execute("UPDATE billing_account SET balance_nano=?"
                         " WHERE tenant_id='static-smoke'", (RECHARGE,))
            # Chapter-9 §9.5.2（ADR-0007）：billing.enabled 下 SqliteUsageLedger
            # 要求显式项目额度授权（加 key 不能凭空铸额度），scope 为
            # project:<len(tenant)>:<tenant><project>，与 key 的归属元数据对齐。
            conn.execute(
                "INSERT OR IGNORE INTO token_quota (scope, quota) VALUES (?, ?)",
                ("project:" + str(len("static-smoke")) + ":" + "static-smoke" + "recovery",
                 1_000_000))
            conn.commit()
            conn.close()
            request = urllib.request.Request(
                f"http://127.0.0.1:{gateway_port}/v1beta/models/{MODEL}:generateContent",
                data=json.dumps({"contents": [{"role": "user",
                                               "parts": [{"text": "hi"}]}]}).encode(),
                headers={"Content-Type": "application/json", "Idempotency-Key": "settled-key",
                         "Authorization": "Bearer static-smoke-key"})
            response = opener.open(request, timeout=30)
            check("live call settles", response.status == 200)
        finally:
            process.terminate()
            try:
                process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                process.kill()
            log.close()
            mock.shutdown()
            mock.server_close()

        live_balance = sqlite3.connect(live_db).execute(
            "SELECT balance_nano FROM billing_account WHERE tenant_id='static-smoke'"
        ).fetchone()[0]
        check("live ledger holds the debited balance", live_balance == RECHARGE - 1000,
              f"balance={live_balance}")
        with closing(sqlite3.connect(live_db)) as conn, conn:
            call_id, request_id = conn.execute(
                "SELECT billing_call_id,request_id FROM idempotency_record WHERE idem_key='settled-key'"
            ).fetchone()
            check("real dispatch preallocates the reservation ID", bool(request_id) and
                  conn.execute("SELECT status FROM billing_reservation WHERE id=?", (call_id,)).fetchone() == ("settled",))
            # Reconstruct crash boundaries from the actual request digest and authenticated scope.
            conn.execute("UPDATE idempotency_record SET state='inflight' WHERE idem_key='settled-key'")
            for key, link in [("claimed-key", "res-claimed"), ("reserved-key", "res-interrupted"),
                              ("submitted-key", "res-recoverable")]:
                conn.execute("INSERT INTO idempotency_record SELECT scope_key,?,digest,'inflight',?,request_id,"
                             "?,created_at,expires_at FROM idempotency_record WHERE idem_key='settled-key'",
                             (key, link, "token-" + key))
            conn.execute("INSERT INTO billing_reservation (id, tenant_id, project_id, model,"
                         " price_version, amount_nano, status, created_at)"
                         " VALUES ('res-interrupted','static-smoke','recovery',?,1,2000,'reserved',?)",
                         (MODEL, int(time.time() * 1000)))
            conn.execute("INSERT INTO billing_reservation (id, tenant_id, project_id, model,"
                         " price_version, amount_nano, status, created_at)"
                         " VALUES ('res-recoverable','static-smoke','recovery',?,1,5000,'reserved',?)",
                         (MODEL, int(time.time() * 1000)))
            conn.execute("INSERT INTO billing_terminal_evidence (reservation_id, fingerprint, tenant_id,"
                         " project_id, model, attempt_id, route_id, source_version, upstream_request_id,"
                         " submitted, outcome, evidence_known, input_tokens, output_tokens, actual_nano,"
                         " protocol, units, unit, price_version, input_nano_per_million,"
                         " output_nano_per_million, frozen_at, nano_per_image, nano_per_task,"
                         " nano_per_second, failure_stage, updated_at) VALUES ('res-recoverable',"
                         " 'recovery-smoke-fingerprint','static-smoke','recovery',?,'att-recovery',"
                         " 'recovery-route','7','upstream-recovery',1,'settled',1,2000,1000,NULL,NULL,0,NULL,"
                         " 1,1000000,2000000,?,0,0,0,'terminal-write',?)",
                         (MODEL, now, int(time.time() * 1000)))

        if not args.restart_only:
            # --- Phase 2: online backup with manifest ----------------------------
            settled_at = time.time()
            same_disk = subprocess.run(
                [sys.executable, str(ROOT / "bin/backup-control.py"),
                 "--db", str(live_db), "--target", str(work)],
                capture_output=True, text=True, timeout=120)
            check("same-disk backup is refused", same_disk.returncode != 0 and "REFUSED" in same_disk.stderr,
                  same_disk.stderr.strip()[:160])
            backup = subprocess.run(
                [sys.executable, str(ROOT / "bin/backup-control.py"),
                 "--db", str(live_db), "--target", str(backup_dir)],
                capture_output=True, text=True, timeout=120)
            check("backup-control succeeds on a different storage domain",
                  backup.returncode == 0, backup.stderr.strip()[:200])
            if backup.returncode != 0:
                return 1
            backup_info = json.loads(backup.stdout)
            backup_db = Path(backup_info["backup"])
            backup_manifest = json.loads(Path(backup_info["manifest"]).read_text())
            recovery_point_seconds = backup_manifest["createdAtEpochMs"] / 1000 - settled_at
            check("backup recovery point is within one hour of settled traffic",
                  recovery_point_seconds <= 3600, f"recoveryPoint={recovery_point_seconds:.1f}s")

            # --- Phase 3: tamper refusal (digest gate stays closed) --------------
            tampered = work / "tampered.db"
            shutil.copy2(backup_db, tampered)
            shutil.copy2(backup_db.with_suffix(backup_db.suffix + ".manifest.json"),
                         tampered.with_suffix(tampered.suffix + ".manifest.json"))
            tampered_manifest = tampered.with_suffix(tampered.suffix + ".manifest.json")
            manifest = json.loads(tampered_manifest.read_text())
            manifest["file"] = tampered.name
            tampered_manifest.write_text(json.dumps(manifest))
            Files_tamper(tampered)
            refused = subprocess.run(
                [sys.executable, str(ROOT / "bin/restore-control.py"),
                 "--backup", str(tampered), "--target", str(restore_target)],
                capture_output=True, text=True, timeout=120)
            check("tampered backup is refused (gate stays closed)",
                  refused.returncode != 0 and "digest mismatch" in refused.stderr,
                  refused.stderr.strip()[:160])

            # --- Phase 4: verified restore to the independent target -------------
            restore = subprocess.run(
                [sys.executable, str(ROOT / "bin/restore-control.py"),
                 "--backup", str(backup_db), "--target", str(restore_target)],
                capture_output=True, text=True, timeout=120)
            check("verified restore succeeds", restore.returncode == 0,
                  restore.stderr.strip()[:200])
            if restore.returncode != 0:
                return 1
            restored_info = json.loads(restore.stdout)
            restored_balance = sqlite3.connect(restore_target).execute(
                "SELECT balance_nano FROM billing_account WHERE tenant_id='static-smoke'"
            ).fetchone()[0]
            check("restored balance equals the live balance",
                  restored_balance == live_balance, f"restored={restored_balance}")
            # The archive watermark is only set once backups actually archive; this
            # rehearsal never crosses that threshold, so there is nothing to
            # assert here (a decorative always-true check would be dishonest).

        else:
            restore_target = live_db

        # --- Phase 5: restored process stays closed until audited opening ----
        recovery_mock = http.server.ThreadingHTTPServer(("127.0.0.1", mock_port), Gemini)
        threading.Thread(target=recovery_mock.serve_forever, daemon=True).start()
        recovery_command = list(command)
        recovery_env = {**env, "LLMGW_CONTROL_DB": str(restore_target),
                        "LLMGW_RECOVERY_MAINTENANCE": "true"}
        recovery_log = (work / "recovery-gateway.log").open("w")
        recovery_process = subprocess.Popen(recovery_command, cwd=folder, stdout=recovery_log,
                                            stderr=subprocess.STDOUT, env=recovery_env)
        payload = json.dumps({"contents": [{"role": "user", "parts": [{"text": "hi"}]}]}).encode()
        mcp_payload = json.dumps({"jsonrpc": "2.0", "id": 1, "method": "ping", "params": {
            "_meta": {"io.modelcontextprotocol/protocolVersion": "2026-07-28",
                      "io.modelcontextprotocol/clientCapabilities": {}}}}).encode()

        def data_response(key=None):
            request = urllib.request.Request(
                f"http://127.0.0.1:{gateway_port}/v1beta/models/{MODEL}:generateContent",
                data=payload, headers={"Content-Type": "application/json",
                                       "Authorization": "Bearer static-smoke-key"})
            if key:
                request.add_header("Idempotency-Key", key)
            try:
                return opener.open(request, timeout=30)
            except urllib.error.HTTPError as failure:
                return failure

        try:
            deadline = time.time() + 90
            while time.time() < deadline:
                try:
                    with opener.open(f"http://127.0.0.1:{gateway_port}/actuator/health", timeout=1) as response:
                        if response.status == 200:
                            break
                except Exception:
                    time.sleep(0.5)
            else:
                raise AssertionError("restored gateway startup timeout")

            with data_response() as response:
                body = response.read()
                check("maintenance rejects data plane before upstream", response.status == 503,
                      f"status={response.status}")
                check("maintenance response carries retry advice",
                      response.headers.get("Retry-After") == "1" and
                      json.loads(body).get("error", {}).get("message") ==
                      "gateway is in recovery maintenance")
            with opener.open(f"http://127.0.0.1:{gateway_port}/actuator/health", timeout=5) as response:
                check("health remains available during maintenance", response.status == 200)
            mcp_request = urllib.request.Request(
                f"http://127.0.0.1:{gateway_port}/mcp/demo", data=mcp_payload,
                headers={"Content-Type": "application/json", "Accept": "application/json",
                         "Authorization": "Bearer static-smoke-key",
                         "MCP-Protocol-Version": "2026-07-28", "Mcp-Method": "ping"})
            try:
                mcp_response = opener.open(mcp_request, timeout=10)
            except urllib.error.HTTPError as failure:
                mcp_response = failure
            with mcp_response as response:
                mcp_body = response.read()
                check("maintenance rejects MCP before route resolution",
                      response.status == 503 and response.headers.get("Retry-After") == "1" and
                      json.loads(mcp_body).get("error", {}).get("message") ==
                      "gateway is in recovery maintenance", f"status={response.status}")

            cookies = http.cookiejar.CookieJar()
            control = urllib.request.build_opener(urllib.request.ProxyHandler({}),
                                                   urllib.request.HTTPCookieProcessor(cookies))

            def control_request(path, body=None, csrf=None):
                headers = {"Content-Type": "application/json"}
                if csrf is not None:
                    headers["X-CSRF-Token"] = csrf
                request = urllib.request.Request(f"http://127.0.0.1:{gateway_port}" + path,
                    data=None if body is None else json.dumps(body).encode(), method="GET" if body is None else "POST",
                    headers=headers)
                try:
                    response = control.open(request, timeout=15)
                except urllib.error.HTTPError as failure:
                    response = failure
                with response:
                    return response.status, response.read()

            status, _ = control_request("/control/session")
            check("control plane remains reachable during maintenance", status == 401)
            status, raw = control_request("/control/login", {
                "username": "platform", "password": "recovery-admin-password-2026"})
            check("platform admin can authenticate during maintenance", status == 200)
            csrf = json.loads(raw)["csrfToken"]
            status, raw = control_request("/control/billing/reservations/static-smoke/pending")
            pending = json.loads(raw) if status == 200 else []
            check("restart exposes interrupted reservation as pending verification",
                  status == 200 and any(row.get("id") == "res-interrupted" for row in pending),
                  f"status={status} pending={pending}")
            recoverable = next((row for row in pending if row.get("id") == "res-recoverable"), {})
            check("restart preserves known terminal evidence instead of downgrading it",
                  recoverable.get("outcome") == "settled" and recoverable.get("usageKnown") is True
                  and recoverable.get("calculationRequired") is False, f"evidence={recoverable}")
            with sqlite3.connect(restore_target) as conn:
                preserved = conn.execute("SELECT status FROM billing_reservation WHERE id='res-recoverable'").fetchone()
            check("evidence-backed reservation remains reserved after restart",
                  preserved == ("reserved",), f"row={preserved}")
            status, raw = control_request("/control/billing/reservations/res-recoverable/settle-pending",
                                          {"reason": "verified original terminal evidence"}, csrf)
            recovered = json.loads(raw) if status == 200 else {}
            check("original evidence settles the preserved reservation without manual amount",
                  status == 200 and recovered.get("status") == "settled"
                  and recovered.get("postedNano") == 4000 and recovered.get("carryNano") == 0,
                  f"status={status} result={recovered}")
            status, raw = control_request("/control/billing/reservations/res-recoverable/settle-pending",
                                          {"reason": "idempotent replay"}, csrf)
            replayed = json.loads(raw) if status == 200 else {}
            check("terminal recovery replay reports the original settlement",
                  status == 200 and replayed.get("status") == "settled"
                  and replayed.get("postedNano") == 4000, f"status={status} result={replayed}")
            with sqlite3.connect(restore_target) as conn:
                recovered_balance = conn.execute("SELECT balance_nano FROM billing_account"
                                                 " WHERE tenant_id='static-smoke'").fetchone()[0]
                remaining_evidence = conn.execute("SELECT count(*) FROM billing_terminal_evidence"
                                                  " WHERE reservation_id='res-recoverable'").fetchone()[0]
            check("terminal recovery debits exactly once and clears its evidence",
                  recovered_balance == RECHARGE - 5000 and remaining_evidence == 0,
                  f"balance={recovered_balance} evidence={remaining_evidence}")
            status, raw = control_request("/control/billing/reserved/static-smoke")
            check("recovered reservation stops occupying the tenant balance",
                  status == 200 and json.loads(raw).get("reservedNano") == 2000,
                  f"status={status} reserved={raw.decode()}")
            status, _ = control_request("/control/recovery/open", {"reconciliationEvidence": " "})
            check("missing CSRF cannot open the gate", status == 403)
            status, _ = control_request("/control/recovery/open", {"reconciliationEvidence": " "}, csrf)
            check("blank evidence cannot open the gate", status == 400)
            evidence = "watermark verified; gaps=0; revocations checked"
            status, raw = control_request("/control/recovery/open", {
                "reconciliationEvidence": evidence}, csrf)
            check("audited platform-admin request opens the gate",
                  status == 200 and json.loads(raw).get("maintenance") is False and
                  evidence.encode() not in raw)
            for key, link in [("claimed-key", "res-claimed"), ("reserved-key", "res-interrupted"),
                              ("submitted-key", "res-recoverable"), ("settled-key", call_id)]:
                with data_response(key) as duplicate:
                    check("restart blocks duplicate " + key,
                          duplicate.status == 409 and link.encode() in duplicate.read())
                status, raw = control_request("/control/billing/calls/" + link)
                check("lookup after restart " + key, status == 200 and
                      json.loads(raw)["claim"]["state"] == "unknown")
            status, _ = control_request("/control/billing/reservations/res-interrupted/release-pending",
                                        {"reason": "confirmed"}, csrf)
            check("manual release needs evidence", status == 400)
            status, _ = control_request("/control/billing/reservations/res-interrupted/release-pending",
                                        {"reason": "confirmed", "evidenceRef": "ticket-1"}, csrf)
            check("verified release succeeds", status == 200)
            with data_response("reserved-key") as duplicate:
                check("manual closure retains duplicate protection", duplicate.status == 409)
            with data_response() as response:
                resumed_body = response.read()
                check("data plane resumes after opening", response.status == 200,
                      f"status={response.status} body={resumed_body[:300]!r} log="
                      + (work / "recovery-gateway.log").read_text()[-1800:])
            with sqlite3.connect(restore_target) as conn:
                detail = conn.execute("SELECT detail FROM audit_event WHERE action='recovery.open'"
                                      " ORDER BY created_at DESC LIMIT 1").fetchone()[0]
            check("recovery audit stores only the evidence digest",
                  detail == "evidenceSha256=" + hashlib.sha256(evidence.encode()).hexdigest())
        finally:
            recovery_process.terminate()
            try:
                recovery_process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                recovery_process.kill()
            recovery_log.close()
            recovery_mock.shutdown()
            recovery_mock.server_close()

        # --- Phase 6: timing budget ------------------------------------------
        elapsed = time.time() - started
        check("rehearsal completes inside the 4-hour recovery budget", elapsed < 4 * 3600,
              f"elapsed={elapsed:.1f}s")
        check("rehearsal wall time under 1h", elapsed < 3600, f"elapsed={elapsed:.1f}s")

    failures = [name for name, ok, _ in checks if not ok]
    print(f"\n{len(checks) - len(failures)}/{len(checks)} checks passed")
    if failures:
        print("FAILED: " + "; ".join(failures))
        return 1
    return 0


def Files_tamper(path: Path) -> None:
    """Corrupt the copy AFTER its manifest was copied (digest now mismatches)."""
    path.write_bytes(b"\x09\x09\x09\x09\x09")


if __name__ == "__main__":
    sys.exit(main())
