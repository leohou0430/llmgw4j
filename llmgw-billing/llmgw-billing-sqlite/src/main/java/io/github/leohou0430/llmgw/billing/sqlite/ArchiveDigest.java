package io.github.leohou0430.llmgw.billing.sqlite;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HexFormat;

/**
 * Versioned, streaming archive encoding. Null and empty, delimiters and row boundaries
 * remain distinct.
 */
final class ArchiveDigest {

	static final int VERSION = 2;

	private ArchiveDigest() {
	}

	static String current(Connection connection) throws SQLException {
		MessageDigest digest = sha256();
		digest.update("llmgw-billing-archive-v2\n".getBytes(StandardCharsets.UTF_8));
		try (var query = connection.prepareStatement("SELECT id,tenant_id,project_id,model,price_version,amount_nano,"
				+ "status,created_at,settled_at,settled_nano,reason,operator_id,archived_at"
				+ " FROM billing_reservation_archive ORDER BY id"); var rows = query.executeQuery()) {
			while (rows.next()) {
				for (int column = 1; column <= 13; column++) {
					String value = rows.getString(column);
					byte[] bytes = value == null ? null : value.getBytes(StandardCharsets.UTF_8);
					digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes == null ? -1 : bytes.length).array());
					if (bytes != null)
						digest.update(bytes);
				}
			}
		}
		return HexFormat.of().formatHex(digest.digest());
	}

	/**
	 * The old format is read only to validate the evidence before upgrading its coverage.
	 */
	private static String legacy(Connection connection) throws SQLException {
		MessageDigest digest = sha256();
		try (var query = connection.prepareStatement("SELECT id,tenant_id,status,amount_nano,COALESCE(settled_nano,0)"
				+ " FROM billing_reservation_archive ORDER BY id"); var rows = query.executeQuery()) {
			while (rows.next()) {
				String row = rows.getString(1) + '|' + rows.getString(2) + '|' + rows.getString(3) + '|'
						+ rows.getLong(4) + '|' + rows.getLong(5) + '\n';
				digest.update(row.getBytes(StandardCharsets.UTF_8));
			}
		}
		return HexFormat.of().formatHex(digest.digest());
	}

	static void upgradeLegacy(Connection connection) throws SQLException {
		try (var query = connection
			.prepareStatement("SELECT digest,archived_count,high_water_mark FROM billing_archive_watermark WHERE id=1");
				var rows = query.executeQuery()) {
			if (!rows.next()) {
				if (count(connection) != 0)
					throw new SQLException("archive rows have no integrity watermark");
				return;
			}
			if (!rows.getString(1).equals(legacy(connection)) || rows.getLong(2) != count(connection)
					|| rows.getLong(3) != highWaterMark(connection))
				throw new SQLException("legacy archive integrity mismatch; migration refused");
		}
		try (var update = connection
			.prepareStatement("UPDATE billing_archive_watermark SET digest=?,digest_version=? WHERE id=1")) {
			update.setString(1, current(connection));
			update.setInt(2, VERSION);
			update.executeUpdate();
		}
	}

	static long count(Connection connection) throws SQLException {
		try (var query = connection.createStatement();
				var rows = query.executeQuery("SELECT COUNT(*) FROM billing_reservation_archive")) {
			return rows.next() ? rows.getLong(1) : 0;
		}
	}

	static long highWaterMark(Connection connection) throws SQLException {
		try (var query = connection.createStatement();
				var rows = query.executeQuery(
						"SELECT COALESCE(MAX(COALESCE(settled_at,created_at)),0) FROM billing_reservation_archive")) {
			return rows.next() ? rows.getLong(1) : 0;
		}
	}

	private static MessageDigest sha256() {
		try {
			return MessageDigest.getInstance("SHA-256");
		}
		catch (NoSuchAlgorithmException impossible) {
			throw new IllegalStateException(impossible);
		}
	}

}
