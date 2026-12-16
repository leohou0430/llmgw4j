package io.github.leohou0430.llmgw.app;

import io.github.leohou0430.llmgw.control.local.InMemoryRouteVersionStore;
import io.github.leohou0430.llmgw.control.local.RouteVersionService;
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
import io.github.leohou0430.llmgw.persistence.sqlite.SqlitePayloadRecordStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ControlPlaneControllerTest {

	@TempDir
	Path directory;

	private record Fixture(ControlPlaneController controller, Map<String, String> sessions,
			SqliteContext database) implements AutoCloseable {
		@Override
		public void close() {
			database.close();
		}
	}

	private Fixture fixture() throws Exception {
		var database = new SqliteContext(directory.resolve("control.db"), 1000);
		new SchemaMigrator(database).migrate(Migrations.all());
		var payloads = new SqlitePayloadRecordStore(database);
		payloads.put("payload-p1", "t1", "p1", "request-one", "response-one", "{}", 1, Long.MAX_VALUE, false);
		payloads.put("payload-p2", "t1", "p2", "request-two", "response-two", "{}", 2, Long.MAX_VALUE, false);
		payloads.put("payload-t2", "t2", "p2", "request-other", "response-other", "{}", 3, Long.MAX_VALUE, false);
		var sessions = new InMemorySessionStore();
		var accounts = new InMemoryAccountStore();
		var authorizer = new RequestAuthorizer(sessions, HmacCsrfTokenService.randomKey(), accounts,
				new RbacAuthorizationService(), System::currentTimeMillis);
		accounts.create(new Account("viewer", "viewer", "hash", Role.PROJECT_VIEWER, Scope.project("t1", "p1"), true));
		accounts.create(new Account("project", "project", "hash", Role.PROJECT_ADMIN, Scope.project("t1", "p1"), true));
		accounts.create(new Account("tenant", "tenant", "hash", Role.TENANT_ADMIN, Scope.tenant("t1"), true));
		accounts.create(new Account("platform", "platform", "hash", Role.PLATFORM_ADMIN, Scope.platform(), true));
		Map<String, String> ids = new HashMap<>();
		for (String username : List.of("viewer", "project", "tenant", "platform")) {
			Account account = accounts.findByUsername(username).orElseThrow();
			ids.put(username, sessions.create(account.id(), 60_000, System.currentTimeMillis()).id());
		}
		var controller = new ControlPlaneController(new RouteVersionService(new InMemoryRouteVersionStore()), payloads,
				authorizer, new AuditLog(database));
		return new Fixture(controller, ids, database);
	}

	@Test
	void statusReportsWiredControlPlaneAndSafetyInvariant() throws Exception {
		try (var fixture = fixture()) {
			Map<String, Object> status = fixture.controller().status();
			assertEquals("RbacAuthorizationService", status.get("rbac"));
			assertEquals("CredentialIssuer", status.get("keyLifecycle"));
			assertEquals("RouteVersionService", status.get("routeVersions"));
			assertEquals("DefaultConfigValidator", status.get("configValidation"));
			assertEquals(0L, status.get("activeRouteVersion"));
			assertEquals(Boolean.TRUE, status.get("credentialReadDenied"));
		}
	}

	@Test
	void maintenanceStopsWithItsOwnerAndNeverPurgesAnotherInstance() throws Exception {
		try (var first = new SqliteContext(directory.resolve("a.db"), 1000);
				var second = new SqliteContext(directory.resolve("b.db"), 1000)) {
			new SchemaMigrator(first).migrate(Migrations.all());
			new SchemaMigrator(second).migrate(Migrations.all());
			var a = new SqlitePayloadRecordStore(first);
			var b = new SqlitePayloadRecordStore(second);
			for (var store : List.of(a, b))
				store.put("old", "t", "p", "text", "", "", 1, 2, false);
			var registry = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
			try (var worker = new RetentionWorker(a, null, registry)) {
				worker.run();
				assertEquals(0, a.count());
				assertEquals(1, b.count());
				assertEquals(1.0, registry.get("llmgw.retention.deleted").counter().count());
			}
			registry.close();
		}
	}

	@Test
	void exportUsesCompositeCursorAndNeverReturnsExpiredRows() throws Exception {
		try (var fixture = fixture()) {
			var store = new SqlitePayloadRecordStore(fixture.database());
			store.put("expired", "t", "p", "secret", "", "", 50, 1, false);
			assertEquals(true, store.get("expired").isEmpty());
			for (int i = 0; i < 1001; i++)
				store.put("row-" + i, "t", "p", "body", "", "", 10, Long.MAX_VALUE, false);
			String sid = fixture.sessions().get("platform");
			var controller = fixture.controller();
			var first = controller.exportPayloads(sid, null, null, 1000, 1048576);
			var mapper = tools.jackson.databind.json.JsonMapper.builder().build();
			var rows = mapper.readTree(first.getBody());
			assertEquals(1000, rows.size());
			assertEquals("false", first.getHeaders().getFirst("X-LLMGW-EOF"));
			var second = controller.exportPayloads(sid, 10L, first.getHeaders().getFirst("X-LLMGW-Next-Id"), 1000,
					1048576);
			var rest = mapper.readTree(second.getBody());
			assertEquals(4, rest.size());
			var ids = new java.util.HashSet<String>();
			for (var page : List.of(rows, rest))
				for (var row : page)
					ids.add(row.get("id").asText());
			assertEquals(1004, ids.size());
			assertEquals(false, ids.contains("expired"));
			assertEquals(413,
					assertThrows(ResponseStatusException.class, () -> controller.exportPayloads(sid, null, null, 10, 2))
						.getStatusCode()
						.value());
			assertEquals(1, store.purgeExpired(System.currentTimeMillis()));
		}
	}

	@Test
	void manualSettlementRequiresEvidence() {
		assertThrows(ResponseStatusException.class,
				() -> ControlBillingController.evidence(Map.of("reason", "verified")));
		assertThrows(ResponseStatusException.class,
				() -> ControlBillingController.evidence(Map.of("reason", " ", "evidenceRef", "ticket")));
		assertEquals("evidence=ticket reason=checked",
				ControlBillingController.evidence(Map.of("reason", "checked", "evidenceRef", "ticket")));
	}

	@Test
	void payloadReadUsesPersistedOwnerForAuthorization() throws Exception {
		try (var fixture = fixture()) {
			String viewer = fixture.sessions().get("viewer");
			String project = fixture.sessions().get("project");
			String tenant = fixture.sessions().get("tenant");
			String platform = fixture.sessions().get("platform");
			assertEquals("request-one", fixture.controller().payload("payload-p1", project).get("requestBody"));
			assertEquals("request-two", fixture.controller().payload("payload-p2", tenant).get("requestBody"));
			assertEquals("request-other", fixture.controller().payload("payload-t2", platform).get("requestBody"));
			assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class,
					() -> fixture.controller().payload("payload-p1", viewer))
				.getStatusCode());
			assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class,
					() -> fixture.controller().payload("payload-p2", project))
				.getStatusCode());
			assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class,
					() -> fixture.controller().payload("payload-t2", tenant))
				.getStatusCode());
			assertEquals(HttpStatus.NOT_FOUND,
					assertThrows(ResponseStatusException.class, () -> fixture.controller().payload("missing", platform))
						.getStatusCode());
			assertEquals(HttpStatus.UNAUTHORIZED, assertThrows(ResponseStatusException.class,
					() -> fixture.controller().payload("payload-p1", "bogus"))
				.getStatusCode());
		}
	}

}
