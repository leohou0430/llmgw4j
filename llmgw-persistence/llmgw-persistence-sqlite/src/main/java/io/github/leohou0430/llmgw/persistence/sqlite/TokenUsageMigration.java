package io.github.leohou0430.llmgw.persistence.sqlite;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * V15: transactional cumulative values; immutable reservation history remains
 * authoritative.
 */
final class TokenUsageMigration implements Migration {

	@Override
	public int version() {
		return 15;
	}

	@Override
	public void apply(Connection connection) throws SQLException {
		try (Statement s = connection.createStatement()) {
			s.execute(
					"CREATE TABLE token_usage_total (dimension TEXT NOT NULL, scope_id TEXT NOT NULL, key_id TEXT NOT NULL,"
							+ " tokens INTEGER NOT NULL CHECK(typeof(tokens)='integer' AND tokens>=0),"
							+ " requests INTEGER NOT NULL CHECK(typeof(requests)='integer' AND requests>=0),"
							+ " prompt INTEGER NOT NULL CHECK(typeof(prompt)='integer' AND prompt>=0),"
							+ " completion INTEGER NOT NULL CHECK(typeof(completion)='integer' AND completion>=0),"
							+ " errors INTEGER NOT NULL CHECK(typeof(errors)='integer' AND errors>=0),"
							+ " PRIMARY KEY(dimension,scope_id,key_id)) WITHOUT ROWID");
			backfill(s, "key", "key_id", "''", "key_id");
			backfill(s, "project", "project_scope", "''", "project_scope");
			backfill(s, "project_key", "project_scope", "key_id", "project_scope,key_id");
			s.execute(
					"CREATE TRIGGER token_usage_insert AFTER INSERT ON token_reservation BEGIN " + add("NEW") + " END");
			s.execute("CREATE TRIGGER token_usage_delete AFTER DELETE ON token_reservation BEGIN " + subtract("OLD")
					+ " END");
			s.execute("CREATE TRIGGER token_usage_update AFTER UPDATE ON token_reservation BEGIN " + subtract("OLD")
					+ add("NEW") + " END");
		}
	}

	private static void backfill(Statement s, String dimension, String scope, String key, String group)
			throws SQLException {
		s.execute("INSERT INTO token_usage_total SELECT '" + dimension + "'," + scope + "," + key + ",SUM(" + tokens("")
				+ "),SUM(" + visible("") + "),SUM(" + prompt("") + "),SUM(" + completion("") + "),SUM(" + errors("")
				+ ") FROM token_reservation GROUP BY " + group);
	}

	private static String add(String row) {
		return add(row, "key", row + ".key_id", "''") + add(row, "project", row + ".project_scope", "''")
				+ add(row, "project_key", row + ".project_scope", row + ".key_id");
	}

	private static String add(String row, String dimension, String scope, String key) {
		return "INSERT INTO token_usage_total VALUES('" + dimension + "'," + scope + "," + key + "," + tokens(row) + ","
				+ visible(row) + "," + prompt(row) + "," + completion(row) + "," + errors(row) + ")"
				+ " ON CONFLICT(dimension,scope_id,key_id) DO UPDATE SET tokens=tokens+excluded.tokens,"
				+ " requests=requests+excluded.requests,prompt=prompt+excluded.prompt,"
				+ " completion=completion+excluded.completion,errors=errors+excluded.errors;";
	}

	private static String subtract(String row) {
		return subtract(row, "key", row + ".key_id", "''") + subtract(row, "project", row + ".project_scope", "''")
				+ subtract(row, "project_key", row + ".project_scope", row + ".key_id");
	}

	private static String subtract(String row, String dimension, String scope, String key) {
		return "UPDATE token_usage_total SET tokens=tokens-(" + tokens(row) + "),requests=requests-(" + visible(row)
				+ "),prompt=prompt-(" + prompt(row) + "),completion=completion-(" + completion(row)
				+ "),errors=errors-(" + errors(row) + ") WHERE dimension='" + dimension + "' AND scope_id=" + scope
				+ " AND key_id=" + key + ";";
	}

	private static String column(String row, String column) {
		return row.isEmpty() ? column : row + "." + column;
	}

	private static String tokens(String row) {
		return "CASE WHEN " + column(row, "settled") + "=0 THEN " + column(row, "tokens") + " ELSE "
				+ column(row, "prompt") + "+" + column(row, "completion") + " END";
	}

	private static String visible(String row) {
		return "CASE WHEN " + column(row, "settled") + "=1 OR " + column(row, "success") + "=-1 THEN 1 ELSE 0 END";
	}

	private static String prompt(String row) {
		return "CASE WHEN " + column(row, "settled") + "=1 OR " + column(row, "success") + "=-1 THEN "
				+ column(row, "prompt") + " ELSE 0 END";
	}

	private static String completion(String row) {
		return "CASE WHEN " + column(row, "settled") + "=1 OR " + column(row, "success") + "=-1 THEN "
				+ column(row, "completion") + " ELSE 0 END";
	}

	private static String errors(String row) {
		return "CASE WHEN (" + column(row, "settled") + "=1 OR " + column(row, "success") + "=-1) AND "
				+ column(row, "success") + "<>1 THEN 1 ELSE 0 END";
	}

}
