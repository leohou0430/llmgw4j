package io.github.leohou0430.llmgw.billing.sqlite;

import io.github.leohou0430.llmgw.billing.BillingLedger;
import io.github.leohou0430.llmgw.billing.Price;
import io.github.leohou0430.llmgw.billing.ReversalCommand;
import io.github.leohou0430.llmgw.billing.TerminalEvidence;
import io.github.leohou0430.llmgw.billing.Unit;
import io.github.leohou0430.llmgw.billing.UsageEvidence;
import io.github.leohou0430.llmgw.persistence.DatabaseContext;
import io.github.leohou0430.llmgw.persistence.sqlite.Migration;
import io.github.leohou0430.llmgw.persistence.sqlite.Migrations;
import io.github.leohou0430.llmgw.persistence.sqlite.SchemaMigrator;
import io.github.leohou0430.llmgw.persistence.sqlite.SqliteContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ADR-0007 billing semantics against SQLite: atomic nano-CNY admission with limited
 * overdraft, settlement merging the per-tenant carry remainder, pending-verification
 * surviving restarts, voucher-idempotent recharges with reversals, and project
 * sub-limits. Restart is simulated by opening a new SqliteContext over the same file.
 */
class SqliteBillingLedgerTest {

	@TempDir
	Path directory;

	private SqliteBillingLedger ledger(Path file) throws Exception {
		try (var db = new SqliteContext(file, 1000)) {
			new SchemaMigrator(db).migrate(allMigrations());
		}
		return new SqliteBillingLedger(new SqliteContext(file, 1000));
	}

	/** V1..V11 基线（含反射加载的 V10 billing pack）。 */
	private static List<Migration> allMigrations() {
		return Migrations.all();
	}

	private static Price price(long in, long out) {
		return new Price(1, "m", in, out, 0);
	}

	@Test
	void preallocatedIdSurvivesCrashAndManualSettlement() throws Exception {
		Path db = directory.resolve("preallocated.db");
		var before = ledger(db);
		before.recharge("t", 100000, "voucher", "ops");
		var reservation = before.reserveLinked("res-claim", "t", "p", "m", 7, 5000);
		assertEquals("res-claim", reservation.id());
		var after = ledger(db);
		assertEquals("pendingVerify", after.disposition("res-claim").orElseThrow().status());
		after.settlePending("res-claim", 3000, "evidence=ticket-1 reason=verified", "ops");
		var result = after.disposition("res-claim").orElseThrow();
		assertEquals("settled", result.status());
		assertEquals(7, result.priceVersion());
		assertEquals("ops", result.operatorId());
		assertEquals(3000L, result.settledNano());
		assertThrows(IllegalStateException.class, () -> after.settlePending("res-claim", 3000, "duplicate", "ops"));
		assertEquals(97000, after.account("t").orElseThrow().balanceNano());
	}

	@Test
	void accountReadDoesNotCreateAnAccount() throws Exception {
		var ledger = ledger(directory.resolve("read-only.db"));
		assertTrue(ledger.account("absent").isEmpty());
		assertTrue(ledger.account("absent").isEmpty());
	}

	@Test
	void admissionReservesAndSettlePostsWithCarryRemainder() throws Exception {
		var ledger = ledger(directory.resolve("b1.db"));
		ledger.setOverdraft("t1", 1_000_000); // 1 CNY overdraft
		var reservation = ledger.reserve("t1", "p1", "m", 1, 2_500);
		assertNotNull(reservation);
		assertEquals(3_000, reservation.amountNano(), "estimate rounds UP to whole micro");

		var frozen = price(1_000_000, 2_000_000); // $1/M in, $2/M out
		var settle = ledger.settle(reservation.id(), 1_000, 500, frozen);
		// raw = 1000*1 + 500*2 = 2000 nano... wait: tokens×nano/M / 1e6
		// = 1000×1000000/1e6 + 500×2000000/1e6 = 1000 + 1000 = 2000 nano
		assertEquals(2_000, settle.postedNano());
		assertEquals(0, settle.carryNano());
		var account = ledger.account("t1").orElseThrow();
		assertEquals(-2_000, account.balanceNano(), "no recharge: balance goes negative (overdraft)");
	}

	@Test
	void admissionDeniesWhenAvailableAmountIsInsufficient() throws Exception {
		var ledger = ledger(directory.resolve("b2.db"));
		ledger.recharge("t1", 1_000_000, "V-INIT", "ops-1"); // 余额 1M nano
		var first = ledger.reserve("t1", "p1", "m", 1, 600_000);
		assertNotNull(first);
		assertNull(ledger.reserve("t1", "p1", "m", 1, 600_000),
				"available (400k after first reserve) cannot cover another 600k");
	}

	@Test
	void pendingVerificationSurvivesRestart() throws Exception {
		Path file = directory.resolve("b3.db");
		var ledger = ledger(file);
		ledger.recharge("t1", 1_000_000, "V-INIT", "ops-1");
		var reservation = ledger.reserve("t1", "p1", "m", 1, 1_000);
		ledger.markPendingVerify(reservation.id(), "upstream connection lost mid-stream");

		// Restart: a brand-new ledger over the same file sees the pending item.
		var restarted = ledger(file);
		var pending = restarted.pendingVerifications("t1");
		assertEquals(1, pending.size());
		assertEquals(reservation.id(), pending.get(0).id());

		// 核实后结算（管理员处理记录原因与操作者）：1500 nano → 入账完整单位
		// 1000 nano（1 micro），尾数 500 按租户保留。
		var settle = restarted.settlePending(reservation.id(), 1_500, "verified with upstream", "ops-1");
		assertEquals(1_000, settle.postedNano());
		assertEquals(500, settle.carryNano());
		assertTrue(restarted.pendingVerifications("t1").isEmpty());
	}

	@Test
	void interruptedReservationBecomesPendingVerificationOnRestart() throws Exception {
		Path file = directory.resolve("interrupted.db");
		var ledger = ledger(file);
		ledger.recharge("t1", 1_000_000, "V-INIT", "ops-1");
		var reservation = ledger.reserve("t1", "p1", "m", 1, 1_000);

		var restarted = ledger(file);

		assertEquals(List.of(reservation.id()),
				restarted.pendingVerifications("t1").stream().map(r -> r.id()).toList());
		assertEquals(reservation.amountNano(), restarted.reservedNano("t1"));
		assertEquals(1_000_000, restarted.account("t1").orElseThrow().balanceNano());
	}

	@Test
	void releaseReturnsTheReservation() throws Exception {
		var ledger = ledger(directory.resolve("b4.db"));
		ledger.setOverdraft("t1", 1_000_000);
		var reservation = ledger.reserve("t1", "p1", "m", 1, 5_000);
		ledger.release(reservation.id(), "caller cancelled", "ops-1");
		// Released amount frees availability: a full-size estimate fits again.
		assertNotNull(ledger.reserve("t1", "p1", "m", 1, 5_000));
	}

	@Test
	void rechargeIsVoucherIdempotent() throws Exception {
		var ledger = ledger(directory.resolve("b5.db"));
		var first = ledger.recharge("t1", 10_000_000, "V-001", "ops-1");
		var duplicate = ledger.recharge("t1", 10_000_000, "V-001", "ops-1");
		assertEquals(10_000_000, first.amountNano());
		assertTrue(first.amountNano() == duplicate.amountNano());
		assertTrue(duplicate.alreadyRecorded(), "duplicate voucher does not double-credit");
		assertEquals(10_000_000, ledger.account("t1").orElseThrow().balanceNano());
	}

	@Test
	void reversalIsANegativeLedgerEntry() throws Exception {
		var ledger = ledger(directory.resolve("b6.db"));
		ledger.recharge("t1", 5_000_000, "V-001", "ops-1");
		var reversal = ledger.recharge("t1", -5_000_000, "R-001", "ops-1");
		assertTrue(reversal.amountNano() < 0, "冲正流水为负金额");
		assertEquals(0, ledger.account("t1").orElseThrow().balanceNano());
	}

	@Test
	void carryRemainderAccumulatesAcrossSettlements() throws Exception {
		var ledger = ledger(directory.resolve("b7.db"));
		ledger.recharge("t1", 10_000_000, "V-001", "ops-1");
		// price 333 nano/M：1_000_001 tokens → raw = floor(1000001*333/1e6 +0.5)
		// = 333 nano（不足 1 micro=1000 nano）→ 尾数按租户累计。
		var frozen = price(333, 0);
		var r1 = ledger.reserve("t1", "p1", "m", 1, 1_000);
		var s1 = ledger.settle(r1.id(), 1_000_001, 0, frozen);
		assertEquals(0, s1.postedNano(), "333 nano 不足入账单位，全部进尾数");
		assertEquals(333, s1.carryNano());
		var r2 = ledger.reserve("t1", "p1", "m", 1, 1_000);
		var s2 = ledger.settle(r2.id(), 1_000_001, 0, frozen);
		assertEquals(0, s2.postedNano());
		assertEquals(666, s2.carryNano(), "尾数跨结算累计");
		var r3 = ledger.reserve("t1", "p1", "m", 1, 1_000);
		var s3 = ledger.settle(r3.id(), 1_000_001, 0, frozen);
		assertEquals(0, s3.postedNano());
		assertEquals(999, s3.carryNano());
		var r4 = ledger.reserve("t1", "p1", "m", 1, 1_000);
		var s4 = ledger.settle(r4.id(), 1_000_001, 0, frozen);
		// 999 + 333 = 1332 nano → 入账 1000 nano（1 micro），剩余尾数 332。
		assertEquals(1_000, s4.postedNano());
		assertEquals(332, s4.carryNano());
		assertEquals(10_000_000 - 1_000, ledger.account("t1").orElseThrow().balanceNano());
	}

	@Test
	void oversizedAdmissionFailsClosedWithoutLeavingAReservation() throws Exception {
		var ledger = ledger(directory.resolve("overflow-admission.db"));
		ledger.setOverdraft("t1", Long.MAX_VALUE);

		assertThrows(ArithmeticException.class, () -> ledger.reserve("t1", "p1", "m", 1, Long.MAX_VALUE));
		assertEquals(0, ledger.reservedNano("t1"));
	}

	@Test
	void oversizedTokenSettlementFailsClosedAndKeepsTheReservation() throws Exception {
		var ledger = ledger(directory.resolve("overflow-settle.db"));
		ledger.setOverdraft("t1", 1_000);
		var reservation = ledger.reserve("t1", "p1", "m", 1, 1_000);

		assertThrows(ArithmeticException.class, () -> ledger.settle(reservation.id(), Long.MAX_VALUE, Long.MAX_VALUE,
				price(Long.MAX_VALUE, Long.MAX_VALUE)));
		assertEquals(1_000, ledger.reservedNano("t1"));
	}

	@Test
	void settleNanoRejectsCarryOverflowAndCanRetryTheSameReservation() throws Exception {
		var ledger = ledger(directory.resolve("overflow-carry.db"));
		ledger.recharge("t1", 10_000, "V-CARRY", "ops-1");
		var first = ledger.reserve("t1", "p1", "m", 1, 1_000);
		assertEquals(999, ledger.settleNano(first.id(), 999).carryNano());
		var second = ledger.reserve("t1", "p1", "m", 1, 1_000);

		assertThrows(ArithmeticException.class, () -> ledger.settleNano(second.id(), Long.MAX_VALUE));
		assertEquals(1_000, ledger.reservedNano("t1"));
		assertEquals(999, ledger.account("t1").orElseThrow().carryNano());
		assertEquals(10_000, ledger.account("t1").orElseThrow().balanceNano());

		var settled = ledger.settleNano(second.id(), 1);
		assertEquals(1_000, settled.postedNano());
		assertEquals(0, settled.carryNano());
	}

	@Test
	void settlePendingRejectsCarryOverflowAndKeepsVerificationPending() throws Exception {
		var ledger = ledger(directory.resolve("overflow-pending.db"));
		ledger.recharge("t1", 10_000, "V-PENDING", "ops-1");
		var first = ledger.reserve("t1", "p1", "m", 1, 1_000);
		assertEquals(999, ledger.settleNano(first.id(), 999).carryNano());
		var second = ledger.reserve("t1", "p1", "m", 1, 1_000);
		ledger.markPendingVerify(second.id(), "upstream outcome unknown");

		assertThrows(ArithmeticException.class,
				() -> ledger.settlePending(second.id(), Long.MAX_VALUE, "verified", "ops-1"));
		assertEquals(List.of(second.id()), ledger.pendingVerifications("t1").stream().map(r -> r.id()).toList());
		assertEquals(999, ledger.account("t1").orElseThrow().carryNano());

		var settled = ledger.settlePending(second.id(), 1, "verified", "ops-1");
		assertEquals(1_000, settled.postedNano());
		assertEquals(0, settled.carryNano());
	}

	@Test
	void terminalEvidenceSurvivesRestartAndTokenRetryPostsOnlyOnce() throws Exception {
		Path file = directory.resolve("terminal-token.db");
		var ledger = ledger(file);
		ledger.recharge("t1", 1_000_000, "V-TOKEN", "ops-1");
		var reservation = ledger.reserve("t1", "p1", "m", 1, 10_000);
		var frozen = price(1_000_000, 2_000_000);
		var evidence = evidence(reservation, UsageEvidence.known(1_000, 500), null, null, 0, null);
		ledger.recordTerminalEvidence(evidence);

		var restarted = ledger(file);
		assertTrue(restarted.terminalEvidence(reservation.id()).isPresent());
		assertEquals(List.of(reservation.id()),
				restarted.pendingVerifications("t1").stream().map(r -> r.id()).toList());
		var first = restarted.retryTerminal(reservation.id(), "recovered", "ops-1");
		var replay = restarted.retryTerminal(reservation.id(), "recovered", "ops-1");
		assertEquals("settled", first.status());
		assertEquals(2_000, first.postedNano());
		assertEquals(replay, first);
		assertEquals(998_000, restarted.account("t1").orElseThrow().balanceNano());
		assertTrue(restarted.terminalEvidence(reservation.id()).isEmpty());
	}

	@Test
	void nanoEvidenceRetryIsIdempotentAndConflictingEvidenceIsRejected() throws Exception {
		var ledger = ledger(directory.resolve("terminal-nano.db"));
		ledger.recharge("t1", 1_000_000, "V-NANO", "ops-1");
		var reservation = ledger.reserve("t1", "p1", "m", 1, 10_000);
		var evidence = evidence(reservation, UsageEvidence.known(0, 0), 2_500L, null, 0, null);
		ledger.recordTerminalEvidence(evidence);
		ledger.recordTerminalEvidence(evidence);
		assertThrows(IllegalStateException.class, () -> ledger
			.recordTerminalEvidence(evidence(reservation, UsageEvidence.known(0, 0), 3_000L, null, 0, null)));

		var first = ledger.retryTerminal(reservation.id(), "recovered", "ops-1");
		assertEquals(2_000, first.postedNano());
		assertEquals(500, first.carryNano());
		assertEquals(first, ledger.retryTerminal(reservation.id(), "recovered", "ops-1"));
		assertEquals(998_000, ledger.account("t1").orElseThrow().balanceNano());
	}

	@Test
	void terminalRetryAfterCommitAcknowledgementLossDoesNotDoublePost() throws Exception {
		Path file = directory.resolve("terminal-commit.db");
		try (var db = new SqliteContext(file, 1000)) {
			new SchemaMigrator(db).migrate(allMigrations());
		}
		try (var db = new SqliteContext(file, 1000)) {
			var ledger = new SqliteBillingLedger(db);
			ledger.recharge("t1", 1_000_000, "V-COMMIT", "ops-1");
			var reservation = ledger.reserve("t1", "p1", "m", 1, 10_000);
			ledger.recordTerminalEvidence(evidence(reservation, UsageEvidence.known(1_000, 500), null, null, 0, null));
			boolean[] loseAcknowledgement = { false };
			DatabaseContext ambiguous = new DatabaseContext() {
				@Override
				public <T> T transaction(SqlWork<T> work) throws SQLException {
					T result = db.transaction(work);
					if (loseAcknowledgement[0]) {
						loseAcknowledgement[0] = false;
						throw new IllegalStateException("commit acknowledgement lost");
					}
					return result;
				}

				@Override
				public java.sql.Connection connection() throws SQLException {
					return db.connection();
				}

				@Override
				public void close() {
					db.close();
				}
			};
			var recovered = new SqliteBillingLedger(ambiguous);
			loseAcknowledgement[0] = true;
			assertThrows(IllegalStateException.class,
					() -> recovered.retryTerminal(reservation.id(), "recovered", "ops-1"));
			var replay = recovered.retryTerminal(reservation.id(), "recovered", "ops-1");
			assertEquals(2_000, replay.postedNano());
			assertEquals(998_000, recovered.account("t1").orElseThrow().balanceNano());
		}
	}

	@Test
	void calculationFailureRequiresVerifiedAmountInsteadOfDefaultingToZero() throws Exception {
		var ledger = ledger(directory.resolve("terminal-calculation.db"));
		ledger.recharge("t1", 1_000_000, "V-CALC", "ops-1");
		var reservation = ledger.reserve("t1", "p1", "m", 1, 10_000);
		ledger.recordTerminalEvidence(evidence(reservation, UsageEvidence.known(1, 1), null, "images", 2, Unit.IMAGES));

		assertThrows(IllegalStateException.class, () -> ledger.retryTerminal(reservation.id(), "recovered", "ops-1"));
		assertTrue(ledger.terminalEvidence(reservation.id()).isPresent());
		var settled = ledger.settlePending(reservation.id(), 2_500, "operator verified", "ops-1");
		assertEquals(2_000, settled.postedNano());
		assertEquals(500, settled.carryNano());
		assertTrue(ledger.terminalEvidence(reservation.id()).isEmpty());
	}

	@Test
	void unknownTerminalRetryKeepsReservationUntilRelease() throws Exception {
		var ledger = ledger(directory.resolve("terminal-unknown.db"));
		ledger.recharge("t1", 1_000_000, "V-UNKNOWN", "ops-1");
		var reservation = ledger.reserve("t1", "p1", "m", 1, 10_000);
		ledger.recordTerminalEvidence(evidence(reservation, UsageEvidence.unknown(), null, null, 0, null));

		assertEquals("pendingVerify", ledger.retryTerminal(reservation.id(), "unknown", "ops-1").status());
		assertEquals(10_000, ledger.reservedNano("t1"));
		ledger.releasePending(reservation.id(), "verified failure", "ops-1");
		assertEquals(0, ledger.reservedNano("t1"));
		assertEquals("released", ledger.retryTerminal(reservation.id(), "verified failure", "ops-1").status());
	}

	@Test
	void projectSublimitGatesAdmission() throws Exception {
		var ledger = ledger(directory.resolve("b8.db"));
		ledger.setOverdraft("t1", 1_000_000);
		ledger.setProjectSublimit("t1", "p1", 500_000);
		var reservation = ledger.reserve("t1", "p1", "m", 1, 400_000);
		assertNotNull(reservation);
		// 子限额是累计额度：已消费 + 在途预留参与准入；不足则拒绝新调用。
		assertNull(ledger.reserve("t1", "p1", "m", 1, 400_000),
				"project sub-limit (400k reserved of 500k) blocks another 400k");
	}

	@Test
	void overdraftIsMutableByManagement() throws Exception {
		var ledger = ledger(directory.resolve("b9.db"));
		assertNull(ledger.reserve("t1", "p1", "m", 1, 1));
		ledger.setOverdraft("t1", 100_000);
		assertNotNull(ledger.reserve("t1", "p1", "m", 1, 50_000));
		assertEquals(100_000, ledger.account("t1").orElseThrow().overdraftNano());
	}

	@Test
	void reversalReferencesTheOriginalEntryWithIdempotentReplay() throws Exception {
		var ledger = ledger(directory.resolve("b10.db"));
		var entry = ledger.recharge("t1", 1_000_000, "V-001", "ops-1");
		assertEquals(1_000_000, ledger.account("t1").orElseThrow().balanceNano());

		// 冲正引用原流水：整笔负入账。
		var reversal = ledger.reverse(new ReversalCommand(entry.entryId(), "t1", "ops-1", "customer refund", "R-001"));
		assertEquals(-1_000_000, reversal.amountNano());
		assertEquals(0, ledger.account("t1").orElseThrow().balanceNano());

		// 同 operationId 重放 = 幂等命中，不二次扣减。
		var replay = ledger.reverse(new ReversalCommand(entry.entryId(), "t1", "ops-1", "customer refund", "R-001"));
		assertTrue(replay.alreadyRecorded());
		assertEquals(0, ledger.account("t1").orElseThrow().balanceNano());

		// 不同 operationId 再冲正同一原流水 = 拒绝（禁止重复冲正）。
		assertThrows(IllegalStateException.class,
				() -> ledger.reverse(new ReversalCommand(entry.entryId(), "t1", "ops-1", "double reversal", "R-002")));

		// 跨租户引用原流水 = 拒绝。
		assertThrows(IllegalArgumentException.class,
				() -> ledger.reverse(new ReversalCommand(entry.entryId(), "t2", "ops-1", "cross tenant", "R-003")));
	}

	@Test
	void v13UpgradeAddsRecoveryEvidenceWithoutLosingLegacyReservations() throws Exception {
		Path file = directory.resolve("v13-upgrade.db");
		try (var db = new SqliteContext(file, 1000)) {
			new SchemaMigrator(db)
				.migrate(Migrations.all().stream().filter(migration -> migration.version() < 14).toList());
			db.transaction(connection -> {
				try (var statement = connection.createStatement()) {
					statement.execute("INSERT INTO billing_account (tenant_id,balance_nano,updated_at) "
							+ "VALUES ('t1',1000000,1)");
					statement.execute("INSERT INTO billing_reservation "
							+ "(id,tenant_id,project_id,model,price_version,amount_nano,status,created_at) "
							+ "VALUES ('legacy-open','t1','p1','m',1,1000,'reserved',1)");
					statement.execute("INSERT INTO billing_reservation "
							+ "(id,tenant_id,project_id,model,price_version,amount_nano,status,created_at) "
							+ "VALUES ('legacy-pending','t1','p1','m',1,1000,'pendingVerify',1)");
				}
				return null;
			});
			new SchemaMigrator(db).migrate(Migrations.all());
		}
		var upgraded = new SqliteBillingLedger(new SqliteContext(file, 1000));
		assertEquals(List.of("legacy-open", "legacy-pending"),
				upgraded.pendingVerifications("t1").stream().map(BillingLedger.Reservation::id).sorted().toList());
		assertEquals(2_000, upgraded.reservedNano("t1"));
		assertTrue(upgraded.terminalEvidence("legacy-open").isEmpty());
	}

	private static TerminalEvidence evidence(BillingLedger.Reservation reservation, UsageEvidence usage,
			Long actualNano, String protocol, long units, Unit unit) {
		return new TerminalEvidence(reservation.id(), reservation.tenantId(), reservation.projectId(),
				reservation.model(), "attempt-1", "route-1", "v1", "upstream-1", true, "SUCCEEDED", usage, actualNano,
				protocol, units, unit, price(1_000_000, 2_000_000), "terminal-write", "PersistenceException",
				"disk failure", 1);
	}

}
