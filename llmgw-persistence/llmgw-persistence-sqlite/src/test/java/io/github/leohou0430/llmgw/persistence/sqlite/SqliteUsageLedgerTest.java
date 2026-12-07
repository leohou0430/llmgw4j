package io.github.leohou0430.llmgw.persistence.sqlite;

import io.github.leohou0430.llmgw.core.governance.UsageLedger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SqliteUsageLedgerTest {

	@TempDir
	Path directory;

	private static void schema(SqliteContext db) throws Exception {
		new SchemaMigrator(db).migrate(Migrations.all());
	}

	private static UsageLedger.Reservation reservation(String id, String key, long tokens) {
		return new UsageLedger.Reservation(id, key, "t", "p", tokens, 100);
	}

	private static UsageLedger.UsageRecord usage(String key, int prompt, int completion) {
		return new UsageLedger.UsageRecord(key, "model", prompt, completion, 1, true, Instant.now(), 5);
	}

	@Test
	void restartRetainsUnknownAndSettlementIsIdempotent() throws Exception {
		Path file = directory.resolve("quota.db");
		try (var db = new SqliteContext(file, 1000)) {
			schema(db);
			var ledger = new SqliteUsageLedger(db);
			ledger.setProjectQuota("t", "p", 10, "admin", "initial allowance");
			assertTrue(ledger.tryReserve(reservation("a", "k1", 5)));
			ledger.settle("a", usage("k1", 1, 1), false);
			assertEquals(1, ledger.snapshot().get("k1").errors());
			assertEquals(5, ledger.used("k1"));
		}
		try (var db = new SqliteContext(file, 1000)) {
			var ledger = new SqliteUsageLedger(db);
			assertEquals(5, ledger.projectUsed("t", "p"));
			assertFalse(ledger.tryReserve(reservation("b", "k2", 6)));
			ledger.settle("a", usage("k1", 1, 1), true);
			ledger.settle("a", usage("k1", 8, 8), true);
			assertEquals(2, ledger.used("k1"));
			assertEquals(1, ledger.snapshot().get("k1").requests());
			assertEquals(1, ledger.snapshot("t", "p").get("k1").requests());
			assertTrue(ledger.snapshot("other", "p").isEmpty());
			assertTrue(ledger.tryReserve(reservation("b", "k2", 8)));
			ledger.setProjectQuota("t", "p", 1, "admin", "reduce allowance");
			assertEquals(10, ledger.projectUsed("t", "p"));
			assertFalse(ledger.tryReserve(reservation("c", "new-key", 1)));
		}
	}

	@Test
	void projectAndKeyReservationsAreAtomicAcrossConcurrentKeys() throws Exception {
		try (var db = new SqliteContext(directory.resolve("atomic.db"), 1000)) {
			schema(db);
			var ledger = new SqliteUsageLedger(db);
			ledger.setProjectQuota("t", "p", 10, "admin", "initial");
			ledger.setKeyQuota("limited", 2, "admin", "key cap");
			assertFalse(ledger.tryReserve(reservation("limited", "limited", 3)));
			try (var pool = Executors.newFixedThreadPool(8)) {
				var start = new CountDownLatch(1);
				var futures = new java.util.ArrayList<Future<Boolean>>();
				for (int i = 0; i < 20; i++) {
					final int n = i;
					futures.add(pool.submit(() -> {
						start.await();
						return ledger.tryReserve(reservation("r" + n, "k" + n, 1));
					}));
				}
				start.countDown();
				int admitted = 0;
				for (var result : futures)
					if (result.get())
						admitted++;
				assertEquals(10, admitted);
				assertEquals(10, ledger.projectUsed("t", "p"));
			}
		}
	}

	@Test
	void unscopedConfigurationKeysRemainCompatibleButPartialScopeIsRejected() throws Exception {
		try (var db = new SqliteContext(directory.resolve("compatibility.db"), 1000)) {
			schema(db);
			var ledger = new SqliteUsageLedger(db);
			assertTrue(ledger.tryReserve(new UsageLedger.Reservation("legacy", "configured", "", "", 3, 5)));
			ledger.settle("legacy", usage("configured", 1, 1), true);
			assertEquals(2, ledger.used("configured"));
			assertThrows(IllegalArgumentException.class,
					() -> ledger.tryReserve(new UsageLedger.Reservation("invalid", "key", "t", "", 1, 5)));
		}
	}

	@Test
	void reconciliationNeverReleasesAnInflightReservation() throws Exception {
		try (var db = new SqliteContext(directory.resolve("reconcile.db"), 1000)) {
			schema(db);
			var ledger = new SqliteUsageLedger(db);
			ledger.setProjectQuota("t", "p", 10, "admin", "initial");
			assertTrue(ledger.tryReserve(reservation("a", "key", 5)));
			assertThrows(IllegalArgumentException.class,
					() -> ledger.reconcile("t", "p", "a", 0, 0, "admin", "verified"));
			assertEquals(5, ledger.projectUsed("t", "p"));
			ledger.settle("a", usage("key", 0, 0), false);
			assertThrows(IllegalArgumentException.class,
					() -> ledger.reconcile("other", "p", "a", 0, 0, "admin", "verified"));
			ledger.reconcile("t", "p", "a", 1, 1, "admin", "upstream verified");
			assertEquals(2, ledger.projectUsed("t", "p"));
			assertThrows(IllegalArgumentException.class,
					() -> ledger.reconcile("t", "p", "a", 0, 0, "admin", "duplicate"));
		}
	}

	@Test
	void quotaAdjustmentAndItsAuditRollbackTogether() throws Exception {
		try (var db = new SqliteContext(directory.resolve("audit.db"), 1000)) {
			schema(db);
			var ledger = new SqliteUsageLedger(db);
			db.transaction(c -> {
				try (var s = c.createStatement()) {
					s.execute(
							"CREATE TRIGGER fail_quota_audit BEFORE INSERT ON token_quota_audit BEGIN SELECT RAISE(ABORT,'audit unavailable'); END");
				}
				return null;
			});
			assertThrows(IllegalStateException.class, () -> ledger.setProjectQuota("t", "p", 10, "admin", "initial"));
			assertFalse(ledger.tryReserve(reservation("a", "key", 1)));
		}
	}

	@Test
	void migrationBackfillsCumulativeTotalsAndDoesNotRunAgain() throws Exception {
		try (var db = new SqliteContext(directory.resolve("old-history.db"), 1000)) {
			var migrator = new SchemaMigrator(db);
			migrator.migrate(Migrations.all().stream().filter(m -> m.version() < 15).toList());
			db.transaction(c -> {
				try (var s = c.createStatement()) {
					s.execute("INSERT INTO token_reservation VALUES('settled','key','project:1:tp',9,1,2,3,1)");
					s.execute("INSERT INTO token_reservation VALUES('unknown','key','project:1:tp',7,0,0,0,-1)");
				}
				return null;
			});
			assertEquals(15, migrator.migrate(Migrations.all()));
			var ledger = new SqliteUsageLedger(db);
			assertEquals(12, ledger.used("key"));
			assertEquals(12, ledger.projectUsed("t", "p"));
			assertEquals(new UsageLedger.UsageSummary(2, 2, 3, 1), ledger.snapshot("t", "p").get("key"));
			assertEquals(15, migrator.migrate(Migrations.all()));
			ledger.reconcile("t", "p", "unknown", 1, 1, "admin", "verified");
			assertEquals(7, ledger.used("key"));
			assertEquals(new UsageLedger.UsageSummary(2, 3, 4, 0), ledger.snapshot().get("key"));
		}
	}

	@Test
	void admissionAndSnapshotsNeverAggregateReservationHistory() throws Exception {
		try (var db = new SqliteContext(directory.resolve("no-scan.db"), 1000)) {
			new SchemaMigrator(db).migrate(Migrations.all());
			io.github.leohou0430.llmgw.persistence.DatabaseContext guarded = new io.github.leohou0430.llmgw.persistence.DatabaseContext() {
				private java.sql.Connection guard(java.sql.Connection c) {
					return (java.sql.Connection) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
							new Class<?>[] { java.sql.Connection.class }, (proxy, method, args) -> {
								if (method.getName().equals("prepareStatement") && args[0] instanceof String sql
										&& sql.toUpperCase(java.util.Locale.ROOT).contains("SUM(")
										&& sql.contains("token_reservation"))
									throw new java.sql.SQLException("history aggregation on the hot path");
								try {
									return method.invoke(c, args);
								}
								catch (java.lang.reflect.InvocationTargetException e) {
									throw e.getCause();
								}
							});
				}

				public java.sql.Connection connection() {
					return guard(db.connection());
				}

				public <T> T read(SqlWork<T> work) throws java.sql.SQLException {
					return db.read(c -> work.run(guard(c)));
				}

				public <T> T transaction(SqlWork<T> work) throws java.sql.SQLException {
					return db.transaction(c -> work.run(guard(c)));
				}

				public void close() {
				}
			};
			var ledger = new SqliteUsageLedger(guarded);
			ledger.setProjectQuota("t", "p", 100, "admin", "initial");
			assertTrue(ledger.tryReserve(reservation("one", "key", 5)));
			assertEquals(5, ledger.used("key"));
			ledger.settle("one", usage("key", 1, 2), true);
			assertEquals(3, ledger.projectUsed("t", "p"));
			assertEquals(1, ledger.snapshot().get("key").requests());
			assertEquals(1, ledger.snapshot("t", "p").get("key").requests());
		}
	}

	@Test
	void reservationAndReconciliationRollbackTheirTotals() throws Exception {
		try (var db = new SqliteContext(directory.resolve("rollback-totals.db"), 1000)) {
			new SchemaMigrator(db).migrate(Migrations.all());
			var ledger = new SqliteUsageLedger(db);
			ledger.setProjectQuota("t", "p", 100, "admin", "initial");
			assertThrows(IllegalStateException.class, () -> db.transaction(c -> {
				ledger.tryReserve(reservation("rollback", "key", 5));
				throw new IllegalStateException("rollback");
			}));
			assertEquals(0, ledger.used("key"));
			assertTrue(ledger.tryReserve(reservation("unknown", "key", 5)));
			ledger.settle("unknown", usage("key", 0, 0), false);
			assertThrows(IllegalStateException.class, () -> db.transaction(c -> {
				ledger.reconcile("t", "p", "unknown", 1, 1, "admin", "verified");
				throw new IllegalStateException("rollback");
			}));
			assertEquals(5, ledger.used("key"));
			assertEquals(1, ledger.snapshot().get("key").errors());
		}
	}

}
