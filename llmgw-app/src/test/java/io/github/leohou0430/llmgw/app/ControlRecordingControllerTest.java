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
import io.github.leohou0430.llmgw.recording.RecordingEntry;
import io.github.leohou0430.llmgw.recording.RecordingHandle;
import io.github.leohou0430.llmgw.recording.RecordingOwner;
import io.github.leohou0430.llmgw.recording.RecordingPage;
import io.github.leohou0430.llmgw.recording.RecordingStart;
import io.github.leohou0430.llmgw.recording.RecordingStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ControlRecordingControllerTest {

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

	private record Fixture(ControlRecordingController controller, Map<String, String> sessions,
			StubRecordingStore store, SqliteContext database) implements AutoCloseable {
		@Override
		public void close() {
			database.close();
		}
	}

	private Fixture fixture(RecordingStore store) throws Exception {
		var database = new SqliteContext(directory.resolve("control.db"), 1000);
		new SchemaMigrator(database).migrate(Migrations.all());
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
		return new Fixture(new ControlRecordingController(providerOf(store), authorizer, new AuditLog(database)), ids,
				store instanceof StubRecordingStore stub ? stub : null, database);
	}

	@Test
	void readsAreAuthorizedAgainstTheRecordingOwner() throws Exception {
		var store = new StubRecordingStore();
		try (var fixture = fixture(store)) {
			String viewer = fixture.sessions().get("viewer");
			String project = fixture.sessions().get("project");
			String tenant = fixture.sessions().get("tenant");

			assertEquals("p1", fixture.controller().meta("rec-p1", viewer).get("projectId"));
			assertEquals(HttpStatus.FORBIDDEN,
					assertThrows(ResponseStatusException.class, () -> fixture.controller().body("rec-p1", viewer))
						.getStatusCode());
			assertEquals(1, fixture.controller().body("rec-p1", project).size());
			assertEquals(1, fixture.controller().body("rec-p2", tenant).size());
			assertEquals(HttpStatus.FORBIDDEN,
					assertThrows(ResponseStatusException.class, () -> fixture.controller().meta("rec-p2", project))
						.getStatusCode());
			assertEquals(HttpStatus.FORBIDDEN,
					assertThrows(ResponseStatusException.class, () -> fixture.controller().body("rec-t2", project))
						.getStatusCode());
			assertEquals(HttpStatus.FORBIDDEN,
					assertThrows(ResponseStatusException.class, () -> fixture.controller().body("rec-t2", tenant))
						.getStatusCode());
			assertEquals(2, store.reads.get());
			assertEquals(1, store.metadataReads.get(), "body authorization must not scan recording content");
			var audit = new AuditLog(fixture.database());
			assertEquals(1, audit.recent("t1", "p1", 10).size());
			assertEquals(1, audit.recent("t1", "p2", 10).size());
			assertTrue(audit.recent("t1", "p1", 10).getFirst().detail().contains("rec-p1"));
			assertTrue(audit.recent("t2", "p2", 10).isEmpty());
		}
	}

	@Test
	void exportIsPlatformOnlyAndUnknownOrUnauthenticatedRequestsFailClosed() throws Exception {
		var store = new StubRecordingStore();
		try (var fixture = fixture(store)) {
			String platform = fixture.sessions().get("platform");
			assertEquals("{\"t\":\"event\",\"p\":\"event\"}\n",
					fixture.controller().export("rec-p1", platform).get("content"));
			assertEquals(HttpStatus.FORBIDDEN,
					assertThrows(ResponseStatusException.class,
							() -> fixture.controller().export("rec-p1", fixture.sessions().get("tenant")))
						.getStatusCode());
			assertEquals(HttpStatus.NOT_FOUND,
					assertThrows(ResponseStatusException.class, () -> fixture.controller().meta("missing", platform))
						.getStatusCode());
			assertEquals(HttpStatus.UNAUTHORIZED,
					assertThrows(ResponseStatusException.class, () -> fixture.controller().meta("rec-p1", "bogus"))
						.getStatusCode());
		}
	}

	@Test
	void disabledRecordingReturnsNotImplemented() throws Exception {
		try (var fixture = fixture(null)) {
			assertEquals(HttpStatus.NOT_IMPLEMENTED,
					assertThrows(ResponseStatusException.class,
							() -> fixture.controller().meta("rec-p1", fixture.sessions().get("platform")))
						.getStatusCode());
		}
	}

	@Test
	void bodyAndExportUseBoundedPagesAfterAuthorization() throws Exception {
		var store = new StubRecordingStore();
		store.forbidWholeRead = true;
		try (var fixture = fixture(store)) {
			assertEquals(1, fixture.controller().body("rec-p1", fixture.sessions().get("project")).size());
			assertEquals("{\"t\":\"event\",\"p\":\"event\"}\n",
					fixture.controller().export("rec-p1", fixture.sessions().get("platform")).get("content"));
		}
	}

	@Test
	void bodyCursorHeadersAndExportCursorAreExplicit() throws Exception {
		var store = new StubRecordingStore();
		store.eof = false;
		try (var fixture = fixture(store)) {
			var response = fixture.controller().bodyPage("rec-p1", fixture.sessions().get("project"), 32, 256);
			assertEquals("32", response.getHeaders().getFirst("X-LLMGW-Next-Offset"));
			assertEquals("false", response.getHeaders().getFirst("X-LLMGW-EOF"));
			assertEquals(1, response.getBody().size());
			assertEquals(32, store.lastOffset);
			assertEquals(256, store.lastMaxBytes);
			var export = fixture.controller().exportPage("rec-p1", fixture.sessions().get("platform"), 32, 256);
			assertEquals(32L, export.get("nextOffset"));
			assertEquals(false, export.get("eof"));
		}
	}

	@Test
	void invalidPageBoundsReturnBadRequestAfterAuthorization() throws Exception {
		var store = new StubRecordingStore();
		try (var fixture = fixture(store)) {
			assertEquals(HttpStatus.BAD_REQUEST,
					assertThrows(ResponseStatusException.class,
							() -> fixture.controller().bodyPage("rec-p1", fixture.sessions().get("project"), -1, 65536))
						.getStatusCode());
			assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException.class,
					() -> fixture.controller().exportPage("rec-p1", fixture.sessions().get("platform"), 0, 1048577))
				.getStatusCode());
		}
	}

	private static final class StubRecordingStore implements RecordingStore {

		private final AtomicInteger reads = new AtomicInteger();

		private final AtomicInteger metadataReads = new AtomicInteger();

		private boolean forbidWholeRead;

		private boolean eof = true;

		private long lastOffset;

		private int lastMaxBytes;

		@Override
		public RecordingHandle open(RecordingStart start) {
			throw new UnsupportedOperationException();
		}

		@Override
		public Optional<RecordingEntry> find(String callId) {
			metadataReads.incrementAndGet();
			return entry(callId);
		}

		@Override
		public Optional<RecordingOwner> owner(String callId) {
			return entry(callId)
				.map(e -> new RecordingOwner(e.callId(), e.requestId(), e.tenantId(), e.projectId(), e.kind()));
		}

		private Optional<RecordingEntry> entry(String callId) {
			return switch (callId) {
				case "rec-p1" ->
					Optional.of(new RecordingEntry(callId, "request-1", "t1", "p1", "chat", 1, "COMPLETE", 32));
				case "rec-p2" ->
					Optional.of(new RecordingEntry(callId, "request-2", "t1", "p2", "chat", 1, "COMPLETE", 32));
				case "rec-t2" ->
					Optional.of(new RecordingEntry(callId, "request-3", "t2", "p2", "chat", 1, "COMPLETE", 32));
				default -> Optional.empty();
			};
		}

		@Override
		public Optional<String> read(String callId) {
			if (forbidWholeRead) {
				throw new AssertionError("controller must not use whole-recording read");
			}
			reads.incrementAndGet();
			return owner(callId).map(entry -> "{\"t\":\"event\",\"p\":\"event\"}\n");
		}

		@Override
		public Optional<RecordingPage> readPage(String callId, long offset, int maxBytes) {
			if (offset < 0 || maxBytes < 1 || maxBytes > 1048576) {
				throw new IllegalArgumentException("invalid page bounds");
			}
			lastOffset = offset;
			lastMaxBytes = maxBytes;
			reads.incrementAndGet();
			return owner(callId).map(entry -> new RecordingPage("{\"t\":\"event\",\"p\":\"event\"}\n", 32, eof));
		}

		@Override
		public boolean healthy() {
			return true;
		}

		@Override
		public int purgeExpired() {
			return 0;
		}

	}

}
