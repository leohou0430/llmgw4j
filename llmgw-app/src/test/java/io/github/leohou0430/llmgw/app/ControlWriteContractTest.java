package io.github.leohou0430.llmgw.app;

import io.github.leohou0430.llmgw.approval.sqlite.SqliteApprovalService;
import io.github.leohou0430.llmgw.billing.sqlite.SqliteBillingLedger;
import io.github.leohou0430.llmgw.billing.sqlite.SqlitePriceBook;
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
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ControlWriteContractTest {

	@TempDir
	Path directory;

	@Test
	void missingOrWrongCsrfRejectsEveryWriteBeforeMutation() throws Exception {
		try (var fixture = fixture()) {
			fixture.mvc
				.perform(post("/control/prices/m").contentType(APPLICATION_JSON)
					.content("{\"inputNanoPerMillion\":1000}")
					.cookie(cookie(fixture.platformSid)))
				.andExpect(status().isForbidden());
			fixture.mvc
				.perform(post("/control/prices/m").contentType(APPLICATION_JSON)
					.content("{\"inputNanoPerMillion\":1000}")
					.cookie(cookie(fixture.platformSid))
					.header("X-CSRF-Token", "wrong"))
				.andExpect(status().isForbidden());
			fixture.mvc
				.perform(post("/control/billing/recharge").contentType(APPLICATION_JSON)
					.content("{\"tenantId\":\"t1\",\"amountNano\":1000,\"voucherNo\":\"V-1\"}")
					.cookie(cookie(fixture.platformSid)))
				.andExpect(status().isForbidden());
			fixture.mvc
				.perform(post("/control/billing/recharge").contentType(APPLICATION_JSON)
					.content("{\"tenantId\":\"t1\",\"amountNano\":1000,\"voucherNo\":\"V-1\"}")
					.cookie(cookie(fixture.platformSid))
					.header("X-CSRF-Token", "wrong"))
				.andExpect(status().isForbidden());
			fixture.mvc
				.perform(post("/control/approvals/" + fixture.approvalId + "/decide").contentType(APPLICATION_JSON)
					.content("{\"approve\":true,\"reason\":\"ok\"}")
					.cookie(cookie(fixture.platformSid)))
				.andExpect(status().isForbidden());
			fixture.mvc
				.perform(post("/control/approvals/" + fixture.approvalId + "/revoke").contentType(APPLICATION_JSON)
					.content("{\"approve\":true,\"reason\":\"stop\"}")
					.cookie(cookie(fixture.platformSid))
					.header("X-CSRF-Token", "wrong"))
				.andExpect(status().isForbidden());
			assertTrue(fixture.priceBook.all().isEmpty());
			assertTrue(fixture.ledger.account("t1").isEmpty());
			assertEquals("PENDING", fixture.approvals.get(fixture.approvalId).orElseThrow().state().name());
			assertEquals(0, fixture.auditCount());
		}
	}

	@Test
	void validCsrfCommitsEachMutationWithOneAuditEvent() throws Exception {
		try (var fixture = fixture()) {
			fixture.mvc.perform(write("/control/prices/m", "{\"inputNanoPerMillion\":1000}", fixture))
				.andExpect(status().isOk());
			fixture.mvc
				.perform(write("/control/billing/recharge",
						"{\"tenantId\":\"t1\",\"amountNano\":1000,\"voucherNo\":\"V-1\"}", fixture))
				.andExpect(status().isOk());
			fixture.mvc
				.perform(write("/control/approvals/" + fixture.approvalId + "/decide",
						"{\"approve\":true,\"reason\":\"ok\"}", fixture))
				.andExpect(status().isOk());
			assertEquals(1, fixture.priceBook.all().size());
			assertEquals(1000L, fixture.ledger.account("t1").orElseThrow().balanceNano());
			assertEquals("APPROVED", fixture.approvals.get(fixture.approvalId).orElseThrow().state().name());
			assertEquals(3, fixture.auditCount());
		}
	}

	@Test
	void auditStorageFullReturnsServiceUnavailableAndRollsBack() throws Exception {
		try (var fixture = fixture()) {
			fixture.database.transaction(connection -> {
				try (var statement = connection.createStatement()) {
					statement.execute("CREATE TRIGGER reject_audit BEFORE INSERT ON audit_event"
							+ " BEGIN SELECT RAISE(ABORT, 'database or disk is full'); END");
				}
				return null;
			});
			fixture.mvc.perform(write("/control/prices/m", "{\"inputNanoPerMillion\":1000}", fixture))
				.andExpect(status().isServiceUnavailable());
			assertTrue(fixture.priceBook.all().isEmpty());
			assertEquals(0, fixture.auditCount());
		}
	}

	@Test
	void wrappedStorageFullBecomesStorageLimitWithoutCommittingAudit() throws Exception {
		try (var fixture = fixture()) {
			var failure = new IllegalStateException("failed to persist catalog state",
					new java.sql.SQLException("database or disk is full"));
			assertThrows(StorageLimitException.class,
					() -> fixture.audit.change("pa-1", "t1", "p1", "catalog.create", "id=g1", () -> {
						throw failure;
					}));
			assertEquals(0, fixture.auditCount());
		}
	}

	@Test
	void nonStorageFailureKeepsItsOriginalTypeAndIdentity() throws Exception {
		try (var fixture = fixture()) {
			var failure = new IllegalStateException("catalog validation failed");
			var thrown = assertThrows(IllegalStateException.class,
					() -> fixture.audit.change("pa-1", "t1", "p1", "catalog.create", "id=g1", () -> {
						throw failure;
					}));
			assertSame(failure, thrown);
			assertEquals(0, fixture.auditCount());
		}
	}

	@Test
	void auditFailureRollsBackEveryMutation() throws Exception {
		try (var fixture = fixture()) {
			fixture.database.transaction(connection -> {
				try (var statement = connection.createStatement()) {
					statement.execute("CREATE TRIGGER reject_audit BEFORE INSERT ON audit_event"
							+ " BEGIN SELECT RAISE(ABORT, 'forced audit failure'); END");
				}
				return null;
			});
			assertThrows(Exception.class,
					() -> fixture.mvc.perform(write("/control/prices/m", "{\"inputNanoPerMillion\":1000}", fixture)));
			assertThrows(Exception.class, () -> fixture.mvc.perform(write("/control/billing/recharge",
					"{\"tenantId\":\"t1\",\"amountNano\":1000,\"voucherNo\":\"V-1\"}", fixture)));
			assertThrows(Exception.class,
					() -> fixture.mvc.perform(write("/control/approvals/" + fixture.approvalId + "/decide",
							"{\"approve\":true,\"reason\":\"ok\"}", fixture)));
			assertTrue(fixture.priceBook.all().isEmpty());
			assertTrue(fixture.ledger.account("t1").isEmpty());
			assertEquals("PENDING", fixture.approvals.get(fixture.approvalId).orElseThrow().state().name());
			assertEquals(0, fixture.auditCount());
		}
	}

	private static MockHttpServletRequestBuilder write(String path, String body, Fixture fixture) {
		return post(path).contentType(APPLICATION_JSON)
			.content(body)
			.cookie(cookie(fixture.platformSid))
			.header("X-CSRF-Token", fixture.platformCsrf);
	}

	private static Cookie cookie(String sid) {
		return new Cookie("llmgw_sid", sid);
	}

	private Fixture fixture() throws Exception {
		var database = new SqliteContext(directory.resolve("control.db"), 1000);
		new SchemaMigrator(database).migrate(Migrations.all());
		var accounts = new InMemoryAccountStore();
		accounts.create(new Account("pa-1", "platform", "hash", Role.PLATFORM_ADMIN, Scope.platform(), true));
		var sessions = new InMemorySessionStore();
		String platformSid = sessions.create("pa-1", 60_000, System.currentTimeMillis()).id();
		var csrf = HmacCsrfTokenService.randomKey();
		var authorizer = new RequestAuthorizer(sessions, csrf, accounts, new RbacAuthorizationService(),
				System::currentTimeMillis);
		var audit = new AuditLog(database);
		var priceBook = new SqlitePriceBook(database);
		var ledger = new SqliteBillingLedger(database);
		var approvals = new SqliteApprovalService(database);
		var approval = approvals.submit("subject", "t1", "p1", "model-op", "one", "1", "digest", "high", 60_000,
				System.currentTimeMillis());
		var prices = new ControlPriceController(providerOf(priceBook), authorizer, audit);
		var billing = new ControlBillingController(providerOf(ledger), authorizer, audit);
		var approvalController = new ControlApprovalController(providerOf(approvals), authorizer, audit);
		var mvc = MockMvcBuilders.standaloneSetup(prices, billing, approvalController)
			.setControllerAdvice(new StorageLimitAdvice())
			.build();
		return new Fixture(database, audit, priceBook, ledger, approvals, approval.id(), mvc, platformSid,
				csrf.issue(platformSid));
	}

	private static <T> org.springframework.beans.factory.ObjectProvider<T> providerOf(T value) {
		return new org.springframework.beans.factory.ObjectProvider<>() {
			@Override
			public T getObject() {
				return value;
			}
		};
	}

	private record Fixture(SqliteContext database, AuditLog audit, SqlitePriceBook priceBook,
			SqliteBillingLedger ledger, SqliteApprovalService approvals, String approvalId, MockMvc mvc,
			String platformSid, String platformCsrf) implements AutoCloseable {
		@Override
		public void close() {
			database.close();
		}

		int auditCount() throws Exception {
			return database.read(connection -> {
				try (var statement = connection.createStatement();
						var rows = statement.executeQuery("SELECT COUNT(*) FROM audit_event")) {
					rows.next();
					return rows.getInt(1);
				}
			});
		}
	}

}
