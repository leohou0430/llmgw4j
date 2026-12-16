package io.github.leohou0430.llmgw.billing.sqlite;

import io.github.leohou0430.llmgw.billing.BillingAccount;
import io.github.leohou0430.llmgw.billing.BillingLedger;
import io.github.leohou0430.llmgw.billing.Price;
import io.github.leohou0430.llmgw.billing.ReversalCommand;
import io.github.leohou0430.llmgw.billing.TerminalEvidence;
import io.github.leohou0430.llmgw.billing.TerminalRecovery;
import io.github.leohou0430.llmgw.billing.Unit;
import io.github.leohou0430.llmgw.billing.UsageEvidence;
import io.github.leohou0430.llmgw.persistence.DatabaseContext;

import java.math.BigInteger;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * SQLite billing ledger (ADR-0007). Admission reservation, settlement with carry
 * remainders and pending-verification all run inside ONE SQLite transaction on the
 * account row, so concurrent callers cannot overspend the available amount and a crash
 * mid-request leaves the reservation row behind (pending-verify across restarts).
 *
 * <p>
 * Amount model: estimates and settlements are computed in whole nano-CNY; admission
 * rounds the estimate UP to a whole micro-CNY; settlement posts the merged whole-micro
 * amount and keeps the per-tenant carry remainder.
 */
public final class SqliteBillingLedger implements BillingLedger, TerminalRecovery {

	private static final int POST_UNIT = 1000; // 1 micro-CNY = 1000 nano

	private final DatabaseContext database;

	public SqliteBillingLedger(DatabaseContext database) {
		this.database = database;
		// A single-process ledger is constructed once; leftover reserved rows belong to
		// an interrupted process.
		inTx(conn -> {
			try (var update = conn.prepareStatement("UPDATE billing_reservation SET status='pendingVerify', reason=?"
					+ " WHERE status='reserved' AND NOT EXISTS (SELECT 1 FROM billing_terminal_evidence e"
					+ " WHERE e.reservation_id=billing_reservation.id)")) {
				update.setString(1, "process restart before terminal settlement");
				update.executeUpdate();
			}
			return null;
		});
	}

	@Override
	public Reservation reserve(String tenantId, String projectId, String model, long priceVersion, long estimateNano) {
		return reserveLinked("res-" + UUID.randomUUID(), tenantId, projectId, model, priceVersion, estimateNano);
	}

	@Override
	public Reservation reserveLinked(String id, String tenantId, String projectId, String model, long priceVersion,
			long estimateNano) {
		if (id == null || id.isBlank()) {
			throw new IllegalArgumentException("missing reservation id");
		}
		// Round the estimate UP to a whole micro (ADR: 预留向上取整).
		long amount = roundUpToMicro(estimateNano);

		long now = System.currentTimeMillis();
		Long version = inTx(conn -> {
			ensureAccount(conn, tenantId, now);
			// Atomic admission inside one statement: the reservation row insert
			// and the availability check share the same synchronized transaction.
			long reserved = reservedNanoTx(conn, tenantId);
			if (!admittedTx(conn, tenantId, reserved, amount)) {
				return null;
			}
			if (!projectWithinSublimitTx(conn, projectId, amount)) {
				// 子限额是累计额度：已消费 + 在途预留参与准入；不足拒绝新调用。
				return null;
			}
			try (var insert = conn.prepareStatement("INSERT INTO billing_reservation (id, tenant_id, project_id, model,"
					+ " price_version, amount_nano, status, created_at)" + " VALUES (?,?,?,?,?,?,'reserved',?)")) {
				insert.setString(1, id);
				insert.setString(2, tenantId);
				insert.setString(3, projectId);
				insert.setString(4, model);
				insert.setLong(5, priceVersion);
				insert.setLong(6, amount);
				insert.setLong(7, now);
				insert.executeUpdate();
			}
			return priceVersion;
		});
		if (version == null) {
			return null;
		}
		return new Reservation(id, tenantId, projectId, model, priceVersion, amount);
	}

	@Override
	public SettleResult settle(String reservationId, long actualInputTokens, long actualOutputTokens, Price frozen) {
		return inTx(conn -> {
			var row = readReservation(conn, reservationId);
			if (row == null || !"reserved".equals(row.status())) {
				throw new IllegalStateException("reservation " + reservationId + " is not in reserved state");
			}
			long raw = rawNano(actualInputTokens, actualOutputTokens, frozen);
			return postSettlement(conn, row, raw, null, null, System.currentTimeMillis());
		});
	}

	@Override
	public SettleResult settleNano(String reservationId, long actualNano) {
		return inTx(conn -> {
			var row = readReservation(conn, reservationId);
			if (row == null || !"reserved".equals(row.status())) {
				throw new IllegalStateException("reservation " + reservationId + " is not in reserved state");
			}
			return postSettlement(conn, row, actualNano, null, null, System.currentTimeMillis());
		});
	}

	@Override
	public void markPendingVerify(String reservationId, String reason) {
		inTx(conn -> {
			try (var update = conn.prepareStatement("UPDATE billing_reservation SET status='pendingVerify', reason=?"
					+ " WHERE id=? AND status='reserved'")) {
				update.setString(1, reason);
				update.setString(2, reservationId);
				if (update.executeUpdate() == 1) {
					deleteEvidence(conn, reservationId);
				}
			}
			return null;
		});
	}

	@Override
	public void release(String reservationId, String reason, String operatorId) {
		inTx(conn -> {
			try (var update = conn
				.prepareStatement("UPDATE billing_reservation SET status='released', reason=?, operator_id=?"
						+ " WHERE id=? AND status='reserved'")) {
				update.setString(1, reason);
				update.setString(2, operatorId);
				update.setString(3, reservationId);
				if (update.executeUpdate() == 1) {
					deleteEvidence(conn, reservationId);
				}
			}
			return null;
		});
	}

	@Override
	public SettleResult settlePending(String reservationId, long actualNano, String reason, String operatorId) {
		return inTx(conn -> {
			var row = readReservation(conn, reservationId);
			if (row == null || (!"pendingVerify".equals(row.status())
					&& !("reserved".equals(row.status()) && hasEvidence(conn, reservationId)))) {
				throw new IllegalStateException("reservation " + reservationId + " is not pending verification");
			}
			return postSettlement(conn, row, actualNano, reason, operatorId, System.currentTimeMillis());
		});
	}

	@Override
	public void releasePending(String reservationId, String reason, String operatorId) {
		inTx(conn -> {
			try (var update = conn
				.prepareStatement("UPDATE billing_reservation SET status='released', reason=?, operator_id=?"
						+ " WHERE id=? AND (status='pendingVerify' OR (status='reserved' AND EXISTS"
						+ " (SELECT 1 FROM billing_terminal_evidence e WHERE e.reservation_id=billing_reservation.id)))")) {
				update.setString(1, reason);
				update.setString(2, operatorId);
				update.setString(3, reservationId);
				if (update.executeUpdate() == 1) {
					deleteEvidence(conn, reservationId);
				}
			}
			return null;
		});
	}

	@Override
	public List<Reservation> pendingVerifications(String tenantId) {
		return inRead(conn -> {
			var list = new ArrayList<Reservation>();
			try (var query = conn.prepareStatement("SELECT id, tenant_id, project_id, model, price_version, amount_nano"
					+ " FROM billing_reservation WHERE tenant_id=? AND (status='pendingVerify' OR"
					+ " (status='reserved' AND EXISTS (SELECT 1 FROM billing_terminal_evidence e"
					+ " WHERE e.reservation_id=billing_reservation.id)))" + " ORDER BY created_at")) {
				query.setString(1, tenantId);
				try (var rows = query.executeQuery()) {
					while (rows.next()) {
						list.add(new Reservation(rows.getString(1), rows.getString(2), rows.getString(3),
								rows.getString(4), rows.getLong(5), rows.getLong(6)));
					}
				}
			}
			return List.copyOf(list);
		});
	}

	@Override
	public void recordTerminalEvidence(TerminalEvidence evidence) {
		inTx(conn -> {
			var row = readReservation(conn, evidence.reservationId());
			if (row == null || (!"reserved".equals(row.status()) && !"pendingVerify".equals(row.status()))
					|| !row.tenantId().equals(evidence.tenantId()) || !row.projectId().equals(evidence.projectId())
					|| !row.model().equals(evidence.model())) {
				throw new IllegalStateException("terminal evidence does not match an open reservation");
			}
			String sql = "INSERT INTO billing_terminal_evidence (reservation_id,fingerprint,tenant_id,project_id,model,"
					+ "attempt_id,route_id,source_version,upstream_request_id,submitted,outcome,evidence_known,"
					+ "input_tokens,output_tokens,actual_nano,protocol,units,unit,price_version,input_nano_per_million,"
					+ "output_nano_per_million,frozen_at,nano_per_image,nano_per_task,nano_per_second,failure_stage,"
					+ "failure_type,failure_message,updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)"
					+ " ON CONFLICT(reservation_id) DO NOTHING";
			try (var insert = conn.prepareStatement(sql)) {
				bindEvidence(insert, evidence);
				if (insert.executeUpdate() == 0) {
					try (var query = conn
						.prepareStatement("SELECT fingerprint FROM billing_terminal_evidence WHERE reservation_id=?")) {
						query.setString(1, evidence.reservationId());
						try (var rows = query.executeQuery()) {
							if (!rows.next() || !rows.getString(1).equals(evidence.fingerprint())) {
								throw new IllegalStateException(
										"conflicting terminal evidence for " + evidence.reservationId());
							}
						}
					}
					try (var update = conn.prepareStatement("UPDATE billing_terminal_evidence SET failure_stage=?,"
							+ " failure_type=?,failure_message=?,updated_at=? WHERE reservation_id=?")) {
						update.setString(1, evidence.failureStage());
						update.setString(2, evidence.failureType());
						update.setString(3, evidence.failureMessage());
						update.setLong(4, evidence.updatedAt());
						update.setString(5, evidence.reservationId());
						update.executeUpdate();
					}
				}
			}
			return null;
		});
	}

	@Override
	public Optional<TerminalEvidence> terminalEvidence(String reservationId) {
		return inRead(conn -> readEvidence(conn, reservationId));
	}

	@Override
	public TerminalRetryResult retryTerminal(String reservationId, String reason, String operatorId) {
		return inTx(conn -> {
			var row = readReservation(conn, reservationId);
			if (row == null) {
				throw new IllegalStateException("unknown reservation " + reservationId);
			}
			if ("settled".equals(row.status()) || "released".equals(row.status())) {
				return new TerminalRetryResult(reservationId, row.status(), row.settledNano(),
						readCarry(conn, row.tenantId()));
			}
			if ("pendingVerify".equals(row.status())) {
				return new TerminalRetryResult(reservationId, row.status(), 0, readCarry(conn, row.tenantId()));
			}
			var evidence = readEvidence(conn, reservationId)
				.orElseThrow(() -> new IllegalStateException("no terminal evidence for " + reservationId));
			if (evidence.calculationRequired()) {
				throw new IllegalStateException("terminal amount requires verified actualNano");
			}
			if (evidence.actualNano() != null) {
				var result = postSettlement(conn, row, evidence.actualNano(), reason, operatorId,
						System.currentTimeMillis());
				return new TerminalRetryResult(reservationId, "settled", result.postedNano(), result.carryNano());
			}
			if (!evidence.usage().known()) {
				try (var update = conn
					.prepareStatement("UPDATE billing_reservation SET status='pendingVerify', reason=?"
							+ " WHERE id=? AND status='reserved'")) {
					update.setString(1, reason);
					update.setString(2, reservationId);
					if (update.executeUpdate() != 1) {
						throw new IllegalStateException("reservation state changed during terminal retry");
					}
				}
				return new TerminalRetryResult(reservationId, "pendingVerify", 0, readCarry(conn, row.tenantId()));
			}
			long raw = rawNano(evidence.usage().inputTokens(), evidence.usage().outputTokens(), evidence.frozen());
			var result = postSettlement(conn, row, raw, reason, operatorId, System.currentTimeMillis());
			return new TerminalRetryResult(reservationId, "settled", result.postedNano(), result.carryNano());
		});
	}

	@Override
	public RechargeResult recharge(String tenantId, long amountNano, String voucherNo, String operatorId) {
		if (amountNano == 0) {
			throw new IllegalArgumentException("recharge amount must be non-zero");
		}
		String id = "rcg-" + UUID.randomUUID();
		long now = System.currentTimeMillis();
		return inTx(conn -> {
			ensureAccount(conn, tenantId, now);
			// Voucher idempotency: UNIQUE(tenant_id, voucher_no) — a duplicate
			// submit returns the original entry without double-crediting.
			try (var insert = conn
				.prepareStatement("INSERT INTO billing_recharge (id, tenant_id, amount_nano, voucher_no,"
						+ " operator_id, kind, created_at) VALUES (?,?,?,?,?,'recharge',?)")) {
				insert.setString(1, id);
				insert.setString(2, tenantId);
				insert.setLong(3, amountNano);
				insert.setString(4, voucherNo);
				insert.setString(5, operatorId);
				insert.setLong(6, now);
				insert.executeUpdate();
			}
			catch (SQLException duplicate) {
				var existing = findByVoucher(conn, tenantId, voucherNo);
				return new RechargeResult(existing.entryId(), tenantId, existing.amountNano(), voucherNo, true);
			}
			try (var credit = conn
				.prepareStatement("UPDATE billing_account SET balance_nano = balance_nano + ?, updated_at = ?"
						+ " WHERE tenant_id = ?")) {
				credit.setLong(1, amountNano);
				credit.setLong(2, now);
				credit.setString(3, tenantId);
				credit.executeUpdate();
			}
			return new RechargeResult(id, tenantId, amountNano, voucherNo, false);
		});
	}

	/**
	 * 冲正（第十一项确认）：整笔负入账引用原充值流水；原流水必须存在、属于本 租户且尚未被冲正；同 operationId 重放幂等返回首次结果。
	 */
	@Override
	public RechargeResult reverse(ReversalCommand command) {
		long now = System.currentTimeMillis();
		return inTx(conn -> {
			ensureAccount(conn, command.tenantId(), now);
			// 引用的原流水必须存在且为正充值（冲正行不能再被冲正）。
			long originalAmount;
			try (var query = conn.prepareStatement("SELECT amount_nano FROM billing_recharge WHERE id=? AND tenant_id=?"
					+ " AND kind='recharge' AND amount_nano > 0")) {
				query.setString(1, command.originalEntryId());
				query.setString(2, command.tenantId());
				try (var rows = query.executeQuery()) {
					if (!rows.next()) {
						throw new IllegalArgumentException(
								"reversal target is not a recharge entry of this tenant: " + command.originalEntryId());
					}
					originalAmount = rows.getLong(1);
				}
			}
			// 已被冲正：同 operationId 重放 = 幂等命中；不同 operationId = 拒绝。
			String previous;
			try (var dup = conn.prepareStatement(
					"SELECT voucher_no FROM billing_recharge WHERE kind='reversal'" + " AND related_id=?")) {
				dup.setString(1, command.originalEntryId());
				try (var rows = dup.executeQuery()) {
					previous = rows.next() ? rows.getString(1) : null;
				}
			}
			if (previous != null) {
				if (previous.equals(command.operationId())) {
					return findByVoucher(conn, command.tenantId(), command.operationId());
				}
				throw new IllegalStateException("entry already reversed: " + command.originalEntryId());
			}
			String id = "rcg-" + UUID.randomUUID();
			try (var insert = conn
				.prepareStatement("INSERT INTO billing_recharge (id, tenant_id, amount_nano, voucher_no,"
						+ " operator_id, kind, related_id, created_at) VALUES (?,?,?,?,?,'reversal',?,?)")) {
				insert.setString(1, id);
				insert.setString(2, command.tenantId());
				insert.setLong(3, -originalAmount);
				insert.setString(4, command.operationId());
				insert.setString(5, command.operatorId());
				insert.setString(6, command.originalEntryId());
				insert.setLong(7, now);
				insert.executeUpdate();
			}
			catch (SQLException duplicate) {
				// UNIQUE(tenant_id, voucher_no) 命中：同 operationId 的并发重放。
				return findByVoucher(conn, command.tenantId(), command.operationId());
			}
			try (var credit = conn
				.prepareStatement("UPDATE billing_account SET balance_nano = balance_nano + ?, updated_at = ?"
						+ " WHERE tenant_id = ?")) {
				credit.setLong(1, -originalAmount);
				credit.setLong(2, now);
				credit.setString(3, command.tenantId());
				credit.executeUpdate();
			}
			return new RechargeResult(id, command.tenantId(), -originalAmount, command.operationId(), false);
		});
	}

	@Override
	public Optional<BillingAccount> account(String tenantId) {
		return inRead(conn -> {
			try (var query = conn
				.prepareStatement("SELECT tenant_id, currency, balance_nano, overdraft_nano, carry_nano"
						+ " FROM billing_account WHERE tenant_id = ?")) {
				query.setString(1, tenantId);
				try (var rows = query.executeQuery()) {
					if (!rows.next()) {
						return Optional.<BillingAccount>empty();
					}
					return Optional.of(new BillingAccount(rows.getString(1), rows.getString(2), rows.getLong(3),
							rows.getLong(4), rows.getLong(5)));
				}
			}
		});
	}

	@Override
	public long reservedNano(String tenantId) {
		return inRead(conn -> {
			try (var query = conn.prepareStatement("SELECT COALESCE(SUM(amount_nano),0) FROM billing_reservation"
					+ " WHERE tenant_id=? AND status IN ('reserved','pendingVerify')")) {
				query.setString(1, tenantId);
				try (var rows = query.executeQuery()) {
					return rows.next() ? rows.getLong(1) : 0L;
				}
			}
		});
	}

	@Override
	public void setOverdraft(String tenantId, long overdraftNano) {
		inTx(conn -> {
			ensureAccount(conn, tenantId, System.currentTimeMillis());
			try (var update = conn.prepareStatement(
					"UPDATE billing_account SET overdraft_nano = ?, updated_at = ?" + " WHERE tenant_id = ?")) {
				update.setLong(1, Math.max(0, overdraftNano));
				update.setLong(2, System.currentTimeMillis());
				update.setString(3, tenantId);
				update.executeUpdate();
			}
			return null;
		});
	}

	@Override
	public void setProjectSublimit(String tenantId, String projectId, long limitNano) {
		inTx(conn -> {
			try (var upsert = conn.prepareStatement("INSERT INTO project_sublimit (project_id, tenant_id, limit_nano)"
					+ " VALUES (?,?,?) ON CONFLICT(project_id)" + " DO UPDATE SET limit_nano = excluded.limit_nano,"
					+ " tenant_id = excluded.tenant_id")) {
				upsert.setString(1, projectId);
				upsert.setString(2, tenantId);
				upsert.setLong(3, Math.max(0, limitNano));
				upsert.executeUpdate();
			}
			return null;
		});
	}

	@Override
	public Optional<Long> projectSublimit(String projectId) {
		return inRead(conn -> {
			try (var query = conn.prepareStatement("SELECT limit_nano FROM project_sublimit WHERE project_id = ?")) {
				query.setString(1, projectId);
				try (var rows = query.executeQuery()) {
					return rows.next() ? Optional.of(rows.getLong(1)) : Optional.<Long>empty();
				}
			}
		});
	}

	// ------------------------------------------------------------ internals

	/**
	 * BillingLedger SPI 方法不抛 SQL 受检异常：SQLite 的受检异常统一包装为 IllegalStateException（与数据面
	 * provider 的运行时异常契约一致）。
	 */
	private <T> T inTx(DatabaseContext.SqlWork<T> work) {
		try {
			return database.transaction(work);
		}
		catch (SQLException e) {
			throw new IllegalStateException("billing transaction failed", e);
		}
	}

	private <T> T inRead(DatabaseContext.SqlWork<T> work) {
		try {
			return database.read(work);
		}
		catch (SQLException e) {
			throw new IllegalStateException("billing read failed", e);
		}
	}

	@Override
	public Optional<Disposition> disposition(String id) {
		return inRead(conn -> {
			String columns = "SELECT id,tenant_id,project_id,price_version,status,settled_nano,operator_id,reason FROM ";
			try (var query = conn.prepareStatement(columns + "billing_reservation WHERE id=? UNION ALL " + columns
					+ "billing_reservation_archive WHERE id=? LIMIT 1")) {
				query.setString(1, id);
				query.setString(2, id);
				try (var rows = query.executeQuery()) {
					if (!rows.next())
						return Optional.empty();
					return Optional.of(new Disposition(rows.getString(1), rows.getString(2), rows.getString(3),
							rows.getLong(4), rows.getString(5), rows.getObject(6) == null ? null : rows.getLong(6),
							rows.getString(7), rows.getString(8)));
				}
			}
		});
	}

	private record ReservationRow(String id, String tenantId, String projectId, String model, long settledNano,
			String status) {
	}

	private ReservationRow readReservation(java.sql.Connection conn, String reservationId) {
		try (var query = conn.prepareStatement("SELECT id, tenant_id, project_id, model, COALESCE(settled_nano,0),"
				+ " status FROM billing_reservation WHERE id = ?")) {
			query.setString(1, reservationId);
			try (var rows = query.executeQuery()) {
				if (!rows.next()) {
					return null;
				}
				return new ReservationRow(rows.getString(1), rows.getString(2), rows.getString(3), rows.getString(4),
						rows.getLong(5), rows.getString(6));
			}
		}
		catch (SQLException e) {
			throw new IllegalStateException(e);
		}
	}

	private SettleResult postSettlement(java.sql.Connection conn, ReservationRow row, long actualNano, String reason,
			String operatorId, long now) throws SQLException {
		long carry = readCarry(conn, row.tenantId());
		long merged = Math.addExact(Math.max(0, actualNano), carry);
		long posted = merged - (merged % POST_UNIT);
		long newCarry = merged - posted;
		String sql = "UPDATE billing_reservation SET status='settled', settled_at=?, settled_nano=?";
		if (reason != null) {
			sql += ", reason=?, operator_id=?";
		}
		sql += " WHERE id=? AND status IN ('reserved','pendingVerify')";
		try (var update = conn.prepareStatement(sql)) {
			update.setLong(1, now);
			update.setLong(2, posted);
			int index = 3;
			if (reason != null) {
				update.setString(index++, reason);
				update.setString(index++, operatorId);
			}
			update.setString(index, row.id());
			if (update.executeUpdate() != 1) {
				throw new IllegalStateException("reservation state changed during settlement");
			}
		}
		try (var post = conn.prepareStatement("UPDATE billing_account SET balance_nano = balance_nano - ?,"
				+ " carry_nano = ?, updated_at = ? WHERE tenant_id = ?")) {
			post.setLong(1, posted);
			post.setLong(2, newCarry);
			post.setLong(3, now);
			post.setString(4, row.tenantId());
			if (post.executeUpdate() != 1) {
				throw new IllegalStateException("billing account missing for " + row.tenantId());
			}
		}
		deleteEvidence(conn, row.id());
		return new SettleResult(row.id(), posted, newCarry);
	}

	private boolean hasEvidence(java.sql.Connection conn, String reservationId) throws SQLException {
		try (var query = conn.prepareStatement("SELECT 1 FROM billing_terminal_evidence WHERE reservation_id=?")) {
			query.setString(1, reservationId);
			try (var rows = query.executeQuery()) {
				return rows.next();
			}
		}
	}

	private void deleteEvidence(java.sql.Connection conn, String reservationId) throws SQLException {
		try (var delete = conn.prepareStatement("DELETE FROM billing_terminal_evidence WHERE reservation_id=?")) {
			delete.setString(1, reservationId);
			delete.executeUpdate();
		}
	}

	private Optional<TerminalEvidence> readEvidence(java.sql.Connection conn, String reservationId)
			throws SQLException {
		try (var query = conn.prepareStatement("SELECT reservation_id,tenant_id,project_id,model,attempt_id,route_id,"
				+ "source_version,upstream_request_id,submitted,outcome,evidence_known,input_tokens,output_tokens,"
				+ "actual_nano,protocol,units,unit,price_version,input_nano_per_million,output_nano_per_million,frozen_at,"
				+ "nano_per_image,nano_per_task,nano_per_second,failure_stage,failure_type,failure_message,updated_at"
				+ " FROM billing_terminal_evidence WHERE reservation_id=?")) {
			query.setString(1, reservationId);
			try (var rows = query.executeQuery()) {
				if (!rows.next()) {
					return Optional.empty();
				}
				String unit = rows.getString("unit");
				Price frozen = new Price(rows.getLong("price_version"), rows.getString("model"),
						rows.getLong("input_nano_per_million"), rows.getLong("output_nano_per_million"),
						rows.getLong("frozen_at"), rows.getLong("nano_per_image"), rows.getLong("nano_per_task"),
						rows.getLong("nano_per_second"));
				long actual = rows.getLong("actual_nano");
				boolean actualNull = rows.wasNull();
				return Optional.of(new TerminalEvidence(rows.getString("reservation_id"), rows.getString("tenant_id"),
						rows.getString("project_id"), rows.getString("model"), rows.getString("attempt_id"),
						rows.getString("route_id"), rows.getString("source_version"),
						rows.getString("upstream_request_id"), rows.getBoolean("submitted"), rows.getString("outcome"),
						new UsageEvidence(rows.getBoolean("evidence_known"), rows.getLong("input_tokens"),
								rows.getLong("output_tokens")),
						actualNull ? null : actual, rows.getString("protocol"), rows.getLong("units"),
						unit == null ? null : Unit.valueOf(unit), frozen, rows.getString("failure_stage"),
						rows.getString("failure_type"), rows.getString("failure_message"), rows.getLong("updated_at")));
			}
		}
	}

	private void bindEvidence(java.sql.PreparedStatement statement, TerminalEvidence evidence) throws SQLException {
		Price frozen = evidence.frozen();
		statement.setString(1, evidence.reservationId());
		statement.setString(2, evidence.fingerprint());
		statement.setString(3, evidence.tenantId());
		statement.setString(4, evidence.projectId());
		statement.setString(5, evidence.model());
		statement.setString(6, evidence.attemptId());
		statement.setString(7, evidence.routeId());
		statement.setString(8, evidence.sourceVersion());
		statement.setString(9, evidence.upstreamRequestId());
		statement.setBoolean(10, evidence.submitted());
		statement.setString(11, evidence.outcome());
		statement.setBoolean(12, evidence.usage().known());
		statement.setLong(13, evidence.usage().inputTokens());
		statement.setLong(14, evidence.usage().outputTokens());
		if (evidence.actualNano() == null) {
			statement.setNull(15, java.sql.Types.BIGINT);
		}
		else {
			statement.setLong(15, evidence.actualNano());
		}
		statement.setString(16, evidence.protocol());
		statement.setLong(17, evidence.units());
		statement.setString(18, evidence.unit() == null ? null : evidence.unit().name());
		statement.setLong(19, frozen.version());
		statement.setLong(20, frozen.inputNanoPerMillion());
		statement.setLong(21, frozen.outputNanoPerMillion());
		statement.setLong(22, frozen.frozenAt());
		statement.setLong(23, frozen.nanoPerImage());
		statement.setLong(24, frozen.nanoPerTask());
		statement.setLong(25, frozen.nanoPerSecond());
		statement.setString(26, evidence.failureStage());
		statement.setString(27, evidence.failureType());
		statement.setString(28, evidence.failureMessage());
		statement.setLong(29, evidence.updatedAt());
	}

	private long readCarry(java.sql.Connection conn, String tenantId) {
		try (var query = conn.prepareStatement("SELECT carry_nano FROM billing_account WHERE tenant_id = ?")) {
			query.setString(1, tenantId);
			try (var rows = query.executeQuery()) {
				return rows.next() ? rows.getLong(1) : 0L;
			}
		}
		catch (SQLException e) {
			throw new IllegalStateException(e);
		}
	}

	private RechargeResult findByVoucher(java.sql.Connection conn, String tenantId, String voucherNo) {
		try (var query = conn
			.prepareStatement("SELECT id, amount_nano FROM billing_recharge WHERE tenant_id=? AND voucher_no=?")) {
			query.setString(1, tenantId);
			query.setString(2, voucherNo);
			try (var rows = query.executeQuery()) {
				if (rows.next()) {
					return new RechargeResult(rows.getString(1), tenantId, rows.getLong(2), voucherNo, true);
				}
			}
		}
		catch (SQLException e) {
			throw new IllegalStateException(e);
		}
		throw new IllegalStateException("voucher row vanished: " + voucherNo);
	}

	private void ensureAccount(java.sql.Connection conn, String tenantId, long now) throws SQLException {
		try (var insert = conn.prepareStatement("INSERT INTO billing_account (tenant_id, currency, balance_nano,"
				+ " overdraft_nano, carry_nano, updated_at) VALUES (?,'CNY',0,0,0,?)"
				+ " ON CONFLICT(tenant_id) DO NOTHING")) {
			insert.setString(1, tenantId);
			insert.setLong(2, now);
			insert.executeUpdate();
		}
	}

	private long reservedNanoTx(java.sql.Connection conn, String tenantId) throws SQLException {
		try (var query = conn.prepareStatement("SELECT COALESCE(SUM(amount_nano),0) FROM billing_reservation"
				+ " WHERE tenant_id=? AND status IN ('reserved','pendingVerify')")) {
			query.setString(1, tenantId);
			try (var rows = query.executeQuery()) {
				return rows.next() ? rows.getLong(1) : 0L;
			}
		}
	}

	/**
	 * 准入判定：余额 + 透支 − 在途预留 ≥ 本次预留（同一事务内读数与判定）。 项目子限额：已消费 + 在途预留 + 本次 ≥ 子限额时拒绝；子限额以
	 * reservation 行的 settled_nano/amount_nano 聚合近似（结算后按实际金额）。
	 */
	private boolean admittedTx(java.sql.Connection conn, String tenantId, long reservedTotal, long amount)
			throws SQLException {
		try (var query = conn
			.prepareStatement("SELECT balance_nano + overdraft_nano FROM billing_account WHERE tenant_id = ?")) {
			query.setString(1, tenantId);
			try (var rows = query.executeQuery()) {
				if (!rows.next()) {
					return false;
				}
				return rows.getLong(1) - reservedTotal >= amount;
			}
		}
	}

	/**
	 * B4 子限额准入：已消费（settled 实际金额）+ 在途预留 + 本次 ≤ 子限额。 子限额未配置（无行）时不限制。
	 */
	private boolean projectWithinSublimitTx(java.sql.Connection conn, String projectId, long amount)
			throws SQLException {
		try (var query = conn.prepareStatement("SELECT limit_nano FROM project_sublimit WHERE project_id = ?")) {
			query.setString(1, projectId);
			try (var rows = query.executeQuery()) {
				if (!rows.next()) {
					return true;
				}
				long limit = rows.getLong(1);
			}
		}
		try (var query = conn
			.prepareStatement("SELECT COALESCE(SUM(CASE WHEN status = 'settled' THEN COALESCE(settled_nano,0)"
					+ " WHEN status IN ('reserved','pendingVerify') THEN amount_nano ELSE 0 END),0)"
					+ " FROM billing_reservation WHERE project_id = ?"
					+ " AND status IN ('settled','reserved','pendingVerify')")) {
			query.setString(1, projectId);
			try (var rows = query.executeQuery()) {
				long used = rows.next() ? rows.getLong(1) : 0L;
				try (var limitQuery = conn
					.prepareStatement("SELECT limit_nano FROM project_sublimit WHERE project_id = ?")) {
					limitQuery.setString(1, projectId);
					try (var limitRows = limitQuery.executeQuery()) {
						if (!limitRows.next()) {
							return true;
						}
						return BigInteger.valueOf(used)
							.add(BigInteger.valueOf(amount))
							.compareTo(BigInteger.valueOf(limitRows.getLong(1))) <= 0;
					}
				}
			}
		}
	}

	private static long roundUpToMicro(long nano) {
		if (nano <= 0) {
			return POST_UNIT;
		}
		BigInteger rounded = BigInteger.valueOf(nano)
			.add(BigInteger.valueOf(POST_UNIT - 1))
			.divide(BigInteger.valueOf(POST_UNIT))
			.multiply(BigInteger.valueOf(POST_UNIT));
		if (rounded.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0) {
			throw new ArithmeticException("billing amount exceeds long range");
		}
		return rounded.longValueExact();
	}

	private static long rawNano(long inputTokens, long outputTokens, Price frozen) {
		BigInteger in = BigInteger.valueOf(Math.max(0, inputTokens))
			.multiply(BigInteger.valueOf(Math.max(0, frozen.inputNanoPerMillion())));
		BigInteger out = BigInteger.valueOf(Math.max(0, outputTokens))
			.multiply(BigInteger.valueOf(Math.max(0, frozen.outputNanoPerMillion())));
		BigInteger raw = in.add(out).add(BigInteger.valueOf(500_000)).divide(BigInteger.valueOf(1_000_000));
		if (raw.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0) {
			throw new ArithmeticException("billing amount exceeds long range");
		}
		return raw.longValueExact();
	}

}
