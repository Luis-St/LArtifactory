package net.luis.artifactory.backup;

import net.luis.artifactory.util.Json;
import org.jspecify.annotations.NonNull;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.sql.*;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Converts the rows of the backed up tables to json objects and back, by the sql type of each column.<br>
 * <p>
 *     The tables are read and written with plain jdbc on the connection of the transaction instead of with the entities of the tables,
 *     because an archive is read by a later server whose entities may have more columns, and its rows are streamed row by row with a fetch size
 *     instead of being loaded into a list. Timestamps are written as ISO-8601 instants, every other value as the json value of its type.
 * </p>
 */
final class BackupRows {

	private BackupRows() {}

	@NonNull
	static String quote(@NonNull String identifier) {
		return "\"" + identifier.replace("\"", "\"\"") + "\"";
	}

	/**
	 * The columns of a table with their sql type, in the order of the table.<br>
	 */
	@NonNull
	static Map<String, Integer> columns(@NonNull Connection connection, @NonNull String table) throws SQLException {
		try (Statement statement = connection.createStatement(); ResultSet result = statement.executeQuery("SELECT * FROM " + quote(table) + " WHERE false")) {
			ResultSetMetaData meta = result.getMetaData();
			Map<String, Integer> columns = new LinkedHashMap<>();
			for (int i = 1; i <= meta.getColumnCount(); i++) {
				columns.put(meta.getColumnName(i), meta.getColumnType(i));
			}
			return columns;
		}
	}

	/**
	 * The current row of the result as a json object.<br>
	 */
	@NonNull
	static ObjectNode read(@NonNull ResultSet result) throws SQLException {
		ResultSetMetaData meta = result.getMetaData();
		ObjectNode row = Json.object();
		for (int i = 1; i <= meta.getColumnCount(); i++) {
			String name = meta.getColumnName(i);
			switch (meta.getColumnType(i)) {
				case Types.BOOLEAN, Types.BIT -> {
					boolean value = result.getBoolean(i);
					row.put(name, result.wasNull() ? null : value);
				}
				case Types.BIGINT, Types.INTEGER, Types.SMALLINT, Types.TINYINT -> {
					long value = result.getLong(i);
					row.put(name, result.wasNull() ? null : value);
				}
				case Types.DOUBLE, Types.FLOAT, Types.REAL, Types.NUMERIC, Types.DECIMAL -> {
					double value = result.getDouble(i);
					row.put(name, result.wasNull() ? null : value);
				}
				case Types.TIMESTAMP, Types.TIMESTAMP_WITH_TIMEZONE -> {
					OffsetDateTime value = result.getObject(i, OffsetDateTime.class);
					row.put(name, value == null ? null : value.toInstant().toString());
				}
				default -> row.put(name, result.getString(i));
			}
		}
		return row;
	}

	/**
	 * Binds a json value to a parameter of the sql type of its column.<br>
	 *
	 * @throws IllegalArgumentException If the value does not fit the type
	 */
	static void bind(@NonNull PreparedStatement statement, int index, int type, JsonNode value) throws SQLException {
		if (value == null || value.isNull()) {
			statement.setNull(index, type);
			return;
		}
		switch (type) {
			case Types.BOOLEAN, Types.BIT -> {
				if (!value.isBoolean()) {
					throw new IllegalArgumentException("Expected a boolean but got " + value);
				}
				statement.setBoolean(index, value.asBoolean());
			}
			case Types.BIGINT, Types.INTEGER, Types.SMALLINT, Types.TINYINT -> {
				if (!value.isIntegralNumber()) {
					throw new IllegalArgumentException("Expected an integer but got " + value);
				}
				statement.setLong(index, value.asLong());
			}
			case Types.DOUBLE, Types.FLOAT, Types.REAL, Types.NUMERIC, Types.DECIMAL -> {
				if (!value.isNumber()) {
					throw new IllegalArgumentException("Expected a number but got " + value);
				}
				statement.setDouble(index, value.asDouble());
			}
			case Types.TIMESTAMP, Types.TIMESTAMP_WITH_TIMEZONE -> statement.setObject(index, Instant.parse(value.asString()).atOffset(ZoneOffset.UTC));
			default -> statement.setString(index, value.isString() ? value.asString() : value.toString());
		}
	}
}
