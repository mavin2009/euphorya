package io.euphorya.connectors.internal.jdbc;
import io.euphorya.connectors.*;

import io.euphorya.source.*;
import java.sql.*;
import java.util.*;

/** JDBC metadata discovery; never samples values or claims that an undeclared key is unique. */
public final class JdbcDiscovery {
    private JdbcDiscovery() {}
    public static TableSource table(JdbcConnector connector, JdbcConnector.Connections connections, String relation, JdbcConnector.Options options) {
        io.euphorya.connectors.internal.jdbc.JdbcTables.identifier(relation);
        try (var db = connections.open()) {
            db.setReadOnly(true);
            var metadata = db.getMetaData(); var schemaName = db.getSchema(); var catalog = db.getCatalog();
            var columns = new LinkedHashMap<String, TableSource.Type>();
            // Metadata table-name arguments are patterns. Filter exact names to handle '_' safely.
            try (var rows = metadata.getColumns(catalog, schemaName, relation, null)) {
                while (rows.next()) if (relation.equals(rows.getString("TABLE_NAME")) && Objects.equals(schemaName, rows.getString("TABLE_SCHEM")))
                    columns.put(rows.getString("COLUMN_NAME"), type(rows.getInt("DATA_TYPE")));
            }
            if (columns.isEmpty()) throw new IllegalArgumentException("No supported table in the connection's current schema: " + relation);
            var keys = new TreeMap<Integer, String>();
            try (var rows = metadata.getPrimaryKeys(catalog, schemaName, relation)) {
                while (rows.next()) keys.put(rows.getInt("KEY_SEQ"), rows.getString("COLUMN_NAME"));
            }
            record Reference(String target, SortedMap<Integer, String> columns, SortedMap<Integer, String> targets) {}
            var references = new TreeMap<String, Reference>();
            try (var rows = metadata.getImportedKeys(catalog, schemaName, relation)) {
                while (rows.next()) {
                    if (!Objects.equals(schemaName, rows.getString("PKTABLE_SCHEM")) || !Objects.equals(catalog, rows.getString("PKTABLE_CAT")))
                        throw new UnsupportedOperationException("Automatic cross-schema foreign keys require explicit mapping");
                    String name = rows.getString("FK_NAME");
                    if (name == null) throw new UnsupportedOperationException("Automatic foreign keys require names");
                    String target = rows.getString("PKTABLE_NAME");
                    var reference = references.computeIfAbsent(name, k -> new Reference(target, new TreeMap<>(), new TreeMap<>()));
                    reference.columns().put(rows.getInt("KEY_SEQ"), rows.getString("FKCOLUMN_NAME"));
                    reference.targets().put(rows.getInt("KEY_SEQ"), rows.getString("PKCOLUMN_NAME"));
                }
            }
            var foreignKeys = references.entrySet().stream().map(e -> new TableSource.ForeignKey(e.getKey(),
                    List.copyOf(e.getValue().columns().values()), e.getValue().target(), List.copyOf(e.getValue().targets().values()))).toList();
            var reader = connector.table(connections, relation, columns, options); var primaryKey = List.copyOf(keys.values());
            return new TableSource() {
                public Map<String, Type> schema() { return reader.schema(); }
                public List<String> primaryKey() { return primaryKey; }
                public List<ForeignKey> foreignKeys() { return foreignKeys; }
                public Snapshot open(QueryBudget budget) { return reader.open(budget); }
            };
        } catch (SQLException e) { throw new IllegalStateException("Cannot discover JDBC table", e); }
    }
    private static TableSource.Type type(int sqlType) {
        return switch (sqlType) {
            case Types.CHAR, Types.VARCHAR, Types.LONGVARCHAR, Types.NCHAR, Types.NVARCHAR, Types.LONGNVARCHAR -> TableSource.Type.TEXT;
            case Types.TINYINT, Types.SMALLINT, Types.INTEGER, Types.BIGINT -> TableSource.Type.INTEGER;
            case Types.DECIMAL, Types.NUMERIC -> TableSource.Type.DECIMAL;
            case Types.REAL, Types.FLOAT, Types.DOUBLE -> TableSource.Type.FLOATING;
            case Types.BOOLEAN, Types.BIT -> TableSource.Type.BOOLEAN;
            default -> throw new UnsupportedOperationException("SQL type requires an explicit lossless mapping: " + sqlType);
        };
    }
}
