package io.github.leohou0430.llmgw.persistence.sqlite;

import io.github.leohou0430.llmgw.persistence.DatabaseContext;
import io.github.leohou0430.llmgw.persistence.PayloadRecordStore;
import io.github.leohou0430.llmgw.persistence.PayloadRecordStore.PayloadRecord;
import io.github.leohou0430.llmgw.persistence.PayloadStoreUnavailableException;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * SQLite 调用正文记录存储（V11）。写入失败（磁盘满 SQLITE_FULL/IO 错误）映射为
 * {@link PayloadStoreUnavailableException}；清理按 expires_at 索引批量删除。
 */
public final class SqlitePayloadRecordStore implements PayloadRecordStore {

	private final DatabaseContext database;

	private final java.time.Clock clock;

	public SqlitePayloadRecordStore(DatabaseContext database) {
		this(database, java.time.Clock.systemUTC());
	}

	public SqlitePayloadRecordStore(DatabaseContext database, java.time.Clock clock) {
		this.database = database;
		this.clock = clock;
		// An optional access path, independent of the installed migration packs.
		try {
			database.transaction(conn -> {
				try (var statement = conn.createStatement()) {
					statement.execute(
							"CREATE INDEX IF NOT EXISTS idx_payload_export ON payload_record(created_at DESC,id DESC)");
				}
				return null;
			});
		}
		catch (SQLException e) {
			throw new PayloadStoreUnavailableException("cannot initialize export index", e);
		}
	}

	@Override
	public void put(String id, String tenantId, String projectId, String requestBody, String responseBody,
			String structured, long createdAtEpochMs, long expiresAtEpochMs, boolean truncated) {
		try {
			database.transaction(conn -> {
				try (var insert = conn
					.prepareStatement("INSERT INTO payload_record (id, tenant_id, project_id, request_body,"
							+ " response_body, structured, created_at, expires_at, truncated)"
							+ " VALUES (?,?,?,?,?,?,?,?,?)")) {
					insert.setString(1, id);
					insert.setString(2, tenantId);
					insert.setString(3, projectId);
					insert.setString(4, requestBody);
					insert.setString(5, responseBody);
					insert.setString(6, structured);
					insert.setLong(7, createdAtEpochMs);
					insert.setLong(8, expiresAtEpochMs);
					insert.setInt(9, truncated ? 1 : 0);
					insert.executeUpdate();
				}
				return null;
			});
		}
		catch (SQLException e) {
			throw new PayloadStoreUnavailableException("payload record write failed (storage full or io error)", e);
		}
	}

	@Override
	public Optional<PayloadRecord> get(String id) {
		try {
			return database.read(conn -> {
				try (var query = conn.prepareStatement("SELECT id, tenant_id, project_id, request_body, response_body,"
						+ " structured, created_at, expires_at, truncated"
						+ " FROM payload_record WHERE id = ? AND expires_at > ?")) {
					query.setString(1, id);
					query.setLong(2, clock.millis());
					try (var rows = query.executeQuery()) {
						if (!rows.next()) {
							return Optional.<PayloadRecord>empty();
						}
						return Optional.of(new PayloadRecord(rows.getString(1), rows.getString(2), rows.getString(3),
								rows.getString(4), rows.getString(5), rows.getString(6), rows.getLong(7),
								rows.getLong(8), rows.getInt(9) != 0));
					}
				}
			});
		}
		catch (SQLException e) {
			throw new PayloadStoreUnavailableException("payload read failed", e);
		}
	}

	@Override
	public int purgeExpired(long nowEpochMs) {
		try {
			return database.transaction(conn -> {
				try (var delete = conn.prepareStatement(
						"DELETE FROM payload_record WHERE rowid IN (SELECT rowid FROM payload_record WHERE expires_at <= ? ORDER BY expires_at LIMIT 256)")) {
					delete.setLong(1, nowEpochMs);
					return delete.executeUpdate();
				}
			});
		}
		catch (SQLException e) {
			throw new PayloadStoreUnavailableException("payload purge failed", e);
		}
	}

	@Override
	public long oldestExpired(long now) {
		try {
			return database.read(conn -> {
				try (var query = conn
					.prepareStatement("SELECT MIN(expires_at) FROM payload_record WHERE expires_at<=?")) {
					query.setLong(1, now);
					try (var rows = query.executeQuery()) {
						return rows.next() ? rows.getLong(1) : 0L;
					}
				}
			});
		}
		catch (SQLException e) {
			throw new PayloadStoreUnavailableException("payload retention check failed", e);
		}
	}

	@Override
	public List<PayloadRecord> listRecent(int limit) {
		var out = new ArrayList<PayloadRecord>();
		visit(null, Math.max(1, limit), out::add);
		return List.copyOf(out);
	}

	@Override
	public void visit(Cursor before, int limit, java.util.function.Predicate<PayloadRecord> visitor) {
		if (limit < 1) {
			throw new IllegalArgumentException("positive limit required");
		}
		try {
			database.read(conn -> {
				String cursor = before == null ? "" : " AND (created_at,id)<(?,?)";
				try (var query = conn.prepareStatement(
						"SELECT id, tenant_id, project_id, request_body, response_body, structured, created_at, expires_at, truncated FROM payload_record WHERE expires_at>?"
								+ cursor + " ORDER BY created_at DESC,id DESC LIMIT ?")) {
					int index = 1;
					query.setLong(index++, clock.millis());
					if (before != null) {
						query.setLong(index++, before.createdAt());
						query.setString(index++, before.id());
					}
					query.setInt(index, limit);
					try (var rows = query.executeQuery()) {
						while (rows.next()) {
							if (!visitor.test(new PayloadRecord(rows.getString(1), rows.getString(2), rows.getString(3),
									rows.getString(4), rows.getString(5), rows.getString(6), rows.getLong(7),
									rows.getLong(8), rows.getInt(9) != 0))) {
								break;
							}
						}
					}
				}
				return null;
			});
		}
		catch (SQLException e) {
			throw new PayloadStoreUnavailableException("payload export failed", e);
		}
	}

	@Override
	public long count() {
		try {
			return database.read(conn -> {
				try (var query = conn.prepareStatement("SELECT COUNT(*) FROM payload_record")) {
					try (var rows = query.executeQuery()) {
						return rows.next() ? rows.getLong(1) : 0L;
					}
				}
			});
		}
		catch (SQLException e) {
			return -1;
		}
	}

}
