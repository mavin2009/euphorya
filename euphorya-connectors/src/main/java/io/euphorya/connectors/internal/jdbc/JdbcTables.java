package io.euphorya.connectors.internal.jdbc;

import io.euphorya.connectors.JdbcConnector;
import io.euphorya.source.*;
import java.sql.*;
import java.util.*;

/** Internal composition boundary for JDBC metadata, transactions and bounded statement leases. */
public final class JdbcTables {
    private JdbcTables() {}
    public static TableSource declared(JdbcConnector.Connections connections, String relation,
                                      Map<String,TableSource.Type> declaredSchema, JdbcConnector.Options options) {
        identifier(relation);
        var schema = Map.copyOf(declaredSchema);
        schema.keySet().forEach(JdbcTables::identifier);
        Objects.requireNonNull(connections); Objects.requireNonNull(options);
        return new TableSource() {
            public Map<String,Type> schema() { return schema; }
            public Snapshot open(QueryBudget budget) {
                budget.check(); Connection connection = null;
                try {
                    connection = connections.open(); connection.setReadOnly(true);
                    connection.setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE); connection.setAutoCommit(false);
                    if (connection.getTransactionIsolation() != Connection.TRANSACTION_SERIALIZABLE)
                        throw new SQLException("Serializable source isolation required");
                    String quote = connection.getMetaData().getIdentifierQuoteString().trim();
                    if (quote.isEmpty()) throw new SQLException("Quoted SQL identifiers required");
                    var primary = new TreeMap<Integer,String>();
                    try (var keys = connection.getMetaData().getPrimaryKeys(connection.getCatalog(), connection.getSchema(), relation)) {
                        while (keys.next()) primary.put(keys.getInt("KEY_SEQ"), keys.getString("COLUMN_NAME"));
                    } catch (SQLFeatureNotSupportedException unavailable) {
                        // Optional optimizer evidence must not disable an otherwise usable reader.
                        primary.clear();
                    }
                    // Only a complete single-column primary key proves a selective scalar lookup.
                    Set<String> unique = primary.size() == 1 && schema.containsKey(primary.firstEntry().getValue())
                            ? Set.of(primary.firstEntry().getValue()) : Set.of();
                    return new JdbcSnapshot(connection, relation, schema, quote, options, unique);
                } catch (SQLException | RuntimeException failure) {
                    if (connection != null) try { connection.close(); } catch (SQLException cleanup) { failure.addSuppressed(cleanup); }
                    throw new IllegalStateException("Cannot open JDBC source snapshot", failure);
                }
            }
        };
    }
    public static void identifier(String value) {
        if (value == null || !value.matches("[A-Za-z_][A-Za-z_0-9]*")) throw new IllegalArgumentException("Simple SQL identifier required");
    }
}

