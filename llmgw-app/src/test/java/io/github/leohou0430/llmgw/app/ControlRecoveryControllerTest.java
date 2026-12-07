package io.github.leohou0430.llmgw.app;

import io.github.leohou0430.llmgw.identity.Account;
import io.github.leohou0430.llmgw.identity.Role;
import io.github.leohou0430.llmgw.identity.Scope;
import io.github.leohou0430.llmgw.identity.local.HmacCsrfTokenService;
import io.github.leohou0430.llmgw.identity.local.InMemoryAccountStore;
import io.github.leohou0430.llmgw.identity.local.InMemorySessionStore;
import io.github.leohou0430.llmgw.identity.local.RbacAuthorizationService;
import io.github.leohou0430.llmgw.identity.local.RequestAuthorizer;
import io.github.leohou0430.llmgw.persistence.sqlite.Migrations;
import io.github.leohou0430.llmgw.persistence.sqlite.SchemaMigrator;
import io.github.leohou0430.llmgw.persistence.sqlite.SqliteContext;
import io.github.leohou0430.llmgw.persistence.sqlite.StorageLimitException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ControlRecoveryControllerTest {

	@TempDir
	Path directory;

	@Test
	void platformAdminOpensWithCsrfAndEvidenceWithoutEchoingTheEvidence() throws Exception {
		try (var fixture = fixture()) {
			String evidence = "watermark=9f2c; gaps=0; revocations verified";
			var response = fixture.controller.open(fixture.platformSid, fixture.platformCsrf,
					new ControlRecoveryController.OpenBody(evidence));

			assertFalse(fixture.gate.isMaintenance());
			assertEquals(Boolean.FALSE, response.get("maintenance"));
			assertFalse(response.toString().contains(evidence));
			var entries = fixture.audit.recent("", "", 10);
			assertEquals(1, entries.size());
			assertEquals("recovery.open", entries.getFirst().action());
			assertEquals("pa-1", entries.getFirst().actorId());
			assertFalse(entries.getFirst().detail().contains(evidence));
			assertTrue(entries.getFirst().detail().contains(sha256(evidence)));
		}
	}

	@Test
	void invalidSessionWrongRoleAndCsrfCannotOpenTheGate() throws Exception {
		try (var fixture = fixture()) {
			var body = new ControlRecoveryController.OpenBody("verified gaps=0");
			assertStatus(HttpStatus.UNAUTHORIZED, () -> fixture.controller.open("missing", fixture.platformCsrf, body));
			assertStatus(HttpStatus.FORBIDDEN,
					() -> fixture.controller.open(fixture.tenantSid, fixture.tenantCsrf, body));
			assertStatus(HttpStatus.FORBIDDEN, () -> fixture.controller.open(fixture.platformSid, null, body));
			assertStatus(HttpStatus.FORBIDDEN, () -> fixture.controller.open(fixture.platformSid, "wrong", body));
			assertTrue(fixture.gate.isMaintenance());
		}
	}

	@Test
	void blankEvidenceIsRejectedBeforeAuditOrOpening() throws Exception {
		try (var fixture = fixture()) {
			assertStatus(HttpStatus.BAD_REQUEST, () -> fixture.controller.open(fixture.platformSid,
					fixture.platformCsrf, new ControlRecoveryController.OpenBody(" \t")));
			assertStatus(HttpStatus.BAD_REQUEST, () -> fixture.controller.open(fixture.platformSid,
					fixture.platformCsrf, new ControlRecoveryController.OpenBody(null)));
			assertTrue(fixture.gate.isMaintenance());
			assertTrue(fixture.audit.recent("", "", 10).isEmpty());
		}
	}

	@Test
	void auditStorageFullKeepsTheGateClosed() throws Exception {
		try (var fixture = fixture()) {
			fixture.database.transaction(connection -> {
				try (var statement = connection.createStatement()) {
					statement.execute("CREATE TRIGGER fail_audit BEFORE INSERT ON audit_event"
							+ " BEGIN SELECT RAISE(ABORT, 'database or disk is full'); END");
				}
				return null;
			});
			assertThrows(StorageLimitException.class, () -> fixture.controller.open(fixture.platformSid,
					fixture.platformCsrf, new ControlRecoveryController.OpenBody("gaps=0")));
			assertTrue(fixture.gate.isMaintenance());
			assertTrue(fixture.audit.recent("", "", 10).isEmpty());
		}
	}

	@Test
	void auditFailureKeepsTheGateClosed() throws Exception {
		try (var fixture = fixture()) {
			fixture.database.transaction(connection -> {
				try (var statement = connection.createStatement()) {
					statement.execute(
							"CREATE TRIGGER fail_audit BEFORE INSERT ON audit_event BEGIN SELECT RAISE(ABORT, 'audit fault'); END");
				}
				return null;
			});
			assertThrows(IllegalStateException.class, () -> fixture.controller.open(fixture.platformSid,
					fixture.platformCsrf, new ControlRecoveryController.OpenBody("gaps=0")));
			assertTrue(fixture.gate.isMaintenance());
		}
	}

	private static void assertStatus(HttpStatus status, Runnable action) {
		var failure = assertThrows(ResponseStatusException.class, action::run);
		assertEquals(status, failure.getStatusCode());
	}

	private static String sha256(String value) throws Exception {
		return HexFormat.of()
			.formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
	}

	private Fixture fixture() throws Exception {
		var database = new SqliteContext(directory.resolve("control.db"), 1000);
		new SchemaMigrator(database).migrate(Migrations.all());
		var accounts = new InMemoryAccountStore();
		accounts.create(new Account("pa-1", "platform", "hash", Role.PLATFORM_ADMIN, Scope.platform(), true));
		accounts.create(new Account("ta-1", "tenant", "hash", Role.TENANT_ADMIN, new Scope("t1", ""), true));
		var sessions = new InMemorySessionStore();
		String platformSid = sessions.create("pa-1", 60_000, System.currentTimeMillis()).id();
		String tenantSid = sessions.create("ta-1", 60_000, System.currentTimeMillis()).id();
		var csrf = HmacCsrfTokenService.randomKey();
		var authorizer = new RequestAuthorizer(sessions, csrf, accounts, new RbacAuthorizationService(),
				System::currentTimeMillis);
		var gate = new RecoveryGate(true);
		var audit = new AuditLog(database);
		return new Fixture(database, gate, audit, new ControlRecoveryController(authorizer, gate, audit), platformSid,
				csrf.issue(platformSid), tenantSid, csrf.issue(tenantSid));
	}

	private record Fixture(SqliteContext database, RecoveryGate gate, AuditLog audit,
			ControlRecoveryController controller, String platformSid, String platformCsrf, String tenantSid,
			String tenantCsrf) implements AutoCloseable {

		@Override
		public void close() {
			database.close();
		}

	}

}
