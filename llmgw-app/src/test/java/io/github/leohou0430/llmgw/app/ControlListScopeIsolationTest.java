package io.github.leohou0430.llmgw.app;

import io.github.leohou0430.llmgw.approval.ApprovalService;
import io.github.leohou0430.llmgw.approval.sqlite.SqliteApprovalService;
import io.github.leohou0430.llmgw.billing.BillingAccount;
import io.github.leohou0430.llmgw.billing.BillingLedger;
import io.github.leohou0430.llmgw.billing.Price;
import io.github.leohou0430.llmgw.billing.ReversalCommand;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ControlListScopeIsolationTest {

	@TempDir
	Path directory;

	private static <T> org.springframework.beans.factory.ObjectProvider<T> providerOf(T value) {
		return new org.springframework.beans.factory.ObjectProvider<>() {
			@Override
			public T getObject() {
				return value;
			}
		};
	}

	private record Fixture(ControlApprovalController approvals, ControlBillingController billing,
			Map<String, String> sessions, SqliteContext database) implements AutoCloseable {
		@Override
		public void close() {
			database.close();
		}
	}

	private Fixture fixture() throws Exception {
		var database = new SqliteContext(directory.resolve("control.db"), 1000);
		new SchemaMigrator(database).migrate(Migrations.all());
		var approvalService = new SqliteApprovalService(database);
		long now = System.currentTimeMillis();
		approvalService.submit("subject", "t1", "p1", "model-op", "one", "1", "digest", "high", 60_000, now);
		approvalService.submit("subject", "t1", "p2", "model-op", "two", "1", "digest", "high", 60_000, now + 1);
		approvalService.submit("subject", "t2", "p2", "model-op", "other", "1", "digest", "high", 60_000, now + 2);
		var sessions = new InMemorySessionStore();
		var accounts = new InMemoryAccountStore();
		var authorizer = new RequestAuthorizer(sessions, HmacCsrfTokenService.randomKey(), accounts,
				new RbacAuthorizationService(), System::currentTimeMillis);
		accounts.create(new Account("project", "project", "hash", Role.PROJECT_ADMIN, Scope.project("t1", "p1"), true));
		accounts.create(new Account("tenant", "tenant", "hash", Role.TENANT_ADMIN, Scope.tenant("t1"), true));
		accounts.create(new Account("platform", "platform", "hash", Role.PLATFORM_ADMIN, Scope.platform(), true));
		Map<String, String> ids = new HashMap<>();
		for (String username : List.of("project", "tenant", "platform")) {
			Account account = accounts.findByUsername(username).orElseThrow();
			ids.put(username, sessions.create(account.id(), 60_000, now).id());
		}
		var audit = new AuditLog(database);
		return new Fixture(new ControlApprovalController(providerOf(approvalService), authorizer, audit),
				new ControlBillingController(providerOf(new PendingLedger()), authorizer, audit), ids, database);
	}

	@SuppressWarnings("unchecked")
	private static List<Map<String, Object>> items(Map<String, Object> result) {
		return (List<Map<String, Object>>) result.get("items");
	}

	@Test
	void approvalDetailUsesStoredOwnerAndNeverCallerSuppliedScope() throws Exception {
		try (var fixture = fixture()) {
			String project = fixture.sessions().get("project");
			String tenant = fixture.sessions().get("tenant");
			String first = (String) items(fixture.approvals().pending("t1", "p1", tenant)).getFirst().get("id");
			String other = (String) items(fixture.approvals().pending("t1", "p2", tenant)).getFirst().get("id");
			assertEquals(first, fixture.approvals().get(first, project).get("id"));
			assertEquals(HttpStatus.FORBIDDEN,
					assertThrows(ResponseStatusException.class, () -> fixture.approvals().get(other, project))
						.getStatusCode());
			assertEquals(HttpStatus.UNAUTHORIZED,
					assertThrows(ResponseStatusException.class, () -> fixture.approvals().get(first, null))
						.getStatusCode());
			assertEquals(HttpStatus.NOT_FOUND,
					assertThrows(ResponseStatusException.class, () -> fixture.approvals().get("apr-missing", project))
						.getStatusCode());
		}
	}

	@Test
	void omittedProjectUsesCallerScopeAndExplicitProjectUsesTheSameTarget() throws Exception {
		try (var fixture = fixture()) {
			String project = fixture.sessions().get("project");
			String tenant = fixture.sessions().get("tenant");
			String platform = fixture.sessions().get("platform");
			assertEquals(List.of("one"),
					items(fixture.approvals().pending("t1", null, project)).stream()
						.map(item -> item.get("targetName"))
						.toList());
			assertEquals(List.of("one", "two"),
					items(fixture.approvals().pending("t1", null, tenant)).stream()
						.map(item -> item.get("targetName"))
						.toList());
			assertEquals(List.of("two"),
					items(fixture.approvals().pending("t1", "p2", tenant)).stream()
						.map(item -> item.get("targetName"))
						.toList());
			assertEquals(2, items(fixture.approvals().pending("t1", null, platform)).size());
			assertEquals(HttpStatus.FORBIDDEN,
					assertThrows(ResponseStatusException.class, () -> fixture.approvals().pending("t1", "p2", project))
						.getStatusCode());
			assertEquals(HttpStatus.FORBIDDEN,
					assertThrows(ResponseStatusException.class, () -> fixture.approvals().pending("t2", null, tenant))
						.getStatusCode());
		}
	}

	@Test
	void pendingVerificationsAreFilteredByProjectScope() throws Exception {
		try (var fixture = fixture()) {
			String project = fixture.sessions().get("project");
			String tenant = fixture.sessions().get("tenant");
			String platform = fixture.sessions().get("platform");
			assertEquals(List.of("r-p1"),
					fixture.billing().pending("t1", project).stream().map(item -> item.get("id")).toList());
			assertEquals(List.of("r-p1", "r-p2"),
					fixture.billing().pending("t1", tenant).stream().map(item -> item.get("id")).toList());
			assertEquals(List.of("r-p1", "r-p2"),
					fixture.billing().pending("t1", platform).stream().map(item -> item.get("id")).toList());
			assertEquals(List.of("r-t2"),
					fixture.billing().pending("t2", platform).stream().map(item -> item.get("id")).toList());
			assertEquals(HttpStatus.FORBIDDEN,
					assertThrows(ResponseStatusException.class, () -> fixture.billing().pending("t2", project))
						.getStatusCode());
		}
	}

	private static final class PendingLedger implements BillingLedger {

		@Override
		public List<Reservation> pendingVerifications(String tenantId) {
			return List
				.of(new Reservation("r-p1", "t1", "p1", "m", 1, 1), new Reservation("r-p2", "t1", "p2", "m", 1, 1),
						new Reservation("r-t2", "t2", "p2", "m", 1, 1))
				.stream()
				.filter(reservation -> reservation.tenantId().equals(tenantId))
				.toList();
		}

		@Override
		public Reservation reserve(String tenantId, String projectId, String model, long priceVersion,
				long estimateNano) {
			throw new UnsupportedOperationException();
		}

		@Override
		public SettleResult settle(String reservationId, long actualInputTokens, long actualOutputTokens,
				Price frozen) {
			throw new UnsupportedOperationException();
		}

		@Override
		public SettleResult settleNano(String reservationId, long actualNano) {
			throw new UnsupportedOperationException();
		}

		@Override
		public void markPendingVerify(String reservationId, String reason) {
			throw new UnsupportedOperationException();
		}

		@Override
		public void release(String reservationId, String reason, String operatorId) {
			throw new UnsupportedOperationException();
		}

		@Override
		public SettleResult settlePending(String reservationId, long actualNano, String reason, String operatorId) {
			throw new UnsupportedOperationException();
		}

		@Override
		public void releasePending(String reservationId, String reason, String operatorId) {
			throw new UnsupportedOperationException();
		}

		@Override
		public RechargeResult recharge(String tenantId, long amountNano, String voucherNo, String operatorId) {
			throw new UnsupportedOperationException();
		}

		@Override
		public RechargeResult reverse(ReversalCommand command) {
			throw new UnsupportedOperationException();
		}

		@Override
		public Optional<BillingAccount> account(String tenantId) {
			throw new UnsupportedOperationException();
		}

		@Override
		public long reservedNano(String tenantId) {
			throw new UnsupportedOperationException();
		}

		@Override
		public void setOverdraft(String tenantId, long overdraftNano) {
			throw new UnsupportedOperationException();
		}

		@Override
		public void setProjectSublimit(String tenantId, String projectId, long limitNano) {
			throw new UnsupportedOperationException();
		}

		@Override
		public Optional<Long> projectSublimit(String projectId) {
			throw new UnsupportedOperationException();
		}

	}

}
