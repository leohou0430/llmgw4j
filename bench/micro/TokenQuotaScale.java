import io.github.leohou0430.llmgw.core.governance.UsageLedger;
import io.github.leohou0430.llmgw.persistence.sqlite.Migrations;
import io.github.leohou0430.llmgw.persistence.sqlite.SchemaMigrator;
import io.github.leohou0430.llmgw.persistence.sqlite.SqliteContext;
import io.github.leohou0430.llmgw.persistence.sqlite.SqliteUsageLedger;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;

/** Standalone JDBC experiment; never an automatic throughput claim or a timing assertion. */
class TokenQuotaScale {

	public static void main(String[] args) throws Exception {
		for (int rows : new int[] { 100_000, 1_000_000 }) {
			Path directory = Files.createTempDirectory("llmgw-token-jdbc-");
			try {
				try (var db = new SqliteContext(directory.resolve("history.db"), 1000)) {
					System.out.println("java=" + System.getProperty("java.runtime.version") + " jdbc_driver=" + db.connection().getMetaData().getDriverVersion());
					var migrator = new SchemaMigrator(db);
					migrator.migrate(Migrations.all().stream().filter(m -> m.version() < 15).toList());
					db.transaction(c -> {
						try (var insert = c.prepareStatement("INSERT INTO token_reservation VALUES(?, 'key', 'project:1:tp', 2, 1, 1, 1, 1)")) {
							for (int i = 0; i < rows; i++) {
								insert.setString(1, "history-" + i);
								insert.addBatch();
								if (i % 10_000 == 9_999)
									insert.executeBatch();
							}
							insert.executeBatch();
						}
						return null;
					});
					long migrationStart = System.nanoTime();
					migrator.migrate(Migrations.all());
					double migrationMs = elapsedMs(migrationStart);
					var ledger = new SqliteUsageLedger(db);
					ledger.setProjectQuota("t", "p", Long.MAX_VALUE, "probe", "standalone scale experiment");
					long expected = rows * 2L;
					if (ledger.used("key") != expected || ledger.projectUsed("t", "p") != expected)
						throw new AssertionError("migration changed cumulative consumption");
					double[] historical = new double[7];
					for (int i = 0; i < historical.length; i++) {
						long start = System.nanoTime();
						db.read(c -> {
							for (String column : new String[] { "key_id", "project_scope" }) {
								try (var query = c.prepareStatement("SELECT SUM(CASE WHEN settled=0 THEN tokens ELSE prompt+completion END) FROM token_reservation WHERE " + column + "=?")) {
									query.setString(1, column.equals("key_id") ? "key" : "project:1:tp");
									try (var result = query.executeQuery()) {
										if (!result.next() || result.getLong(1) != expected)
											throw new AssertionError("historical aggregate mismatch");
									}
								}
							}
							return null;
						});
						historical[i] = elapsedMs(start);
					}
					double[] lookups = new double[200];
					double[] admission = new double[100];
					for (int i = -50; i < lookups.length; i++) {
						long start = System.nanoTime();
						if (ledger.used("key") != expected || ledger.projectUsed("t", "p") != expected)
							throw new AssertionError("fixed lookup mismatch");
						if (i >= 0)
							lookups[i] = elapsedMs(start);
					}
					for (int i = -10; i < admission.length; i++) {
						long start = System.nanoTime();
						String id = "admission-" + i;
						if (!ledger.tryReserve(new UsageLedger.Reservation(id, "key", "t", "p", 1, Long.MAX_VALUE)))
							throw new AssertionError("unexpected rejection");
						ledger.settle(id, new UsageLedger.UsageRecord("key", "m", 0, 0, 0, true, Instant.now(), 1), true);
						if (i >= 0)
							admission[i] = elapsedMs(start);
					}
					if (ledger.used("key") != expected || ledger.snapshot("t", "p").get("key").requests() != rows + 110L)
						throw new AssertionError("admission changed historical accounting");
					System.out.printf(java.util.Locale.ROOT,
							"rows=%d migration_ms=%.3f jdbc_historical_two_sums_median_ms=%.3f fixed_two_lookups_median_ms=%.3f reserve_and_settle_median_ms=%.3f%n",
							rows, migrationMs, median(historical), median(lookups), median(admission));
				}
			}
			finally {
				try (var files = Files.walk(directory)) {
					for (Path path : files.sorted(java.util.Comparator.reverseOrder()).toList())
						Files.delete(path);
				}
			}
		}
	}

	private static double elapsedMs(long start) {
		return (System.nanoTime() - start) / 1_000_000.0;
	}

	private static double median(double[] samples) {
		Arrays.sort(samples);
		return samples[samples.length / 2];
	}

}
