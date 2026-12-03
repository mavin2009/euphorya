package io.euphorya.connectors.internal.jdbc;
import io.euphorya.source.support.SourceCursor;

import io.euphorya.connectors.JdbcConnector;
import io.euphorya.connectors.internal.shared.TableSnapshotBase;
import io.euphorya.model.*;
import io.euphorya.source.*;
import java.sql.*;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import static io.euphorya.source.QueryMetrics.Counter.*;

final class JdbcSnapshot extends TableSnapshotBase {
    private final Connection connection;
    private final String relation, quote, version = UUID.randomUUID().toString();
    private final JdbcConnector.Options options;
    private final JdbcStatementPool statements;
    private final Set<String> uniqueLookupColumns;

    JdbcSnapshot(Connection connection, String relation, Map<String,TableSource.Type> schema,
                 String quote, JdbcConnector.Options options, Set<String> uniqueLookupColumns) {
        super(schema); this.connection = connection; this.relation = relation; this.quote = quote; this.options = options;
        this.uniqueLookupColumns = Set.copyOf(uniqueLookupColumns);
        statements = new JdbcStatementPool(connection, options.maxStatements(), options.reuseStatements());
    }
    public Set<String> indexedColumns() { check(); return uniqueLookupColumns; }
    public double estimatedLookupRows(String column) { check(); return uniqueLookupColumns.contains(column) ? 1 : estimatedRows(); }
    public TableSource.Consistency consistency() { return TableSource.Consistency.SOURCE_TRANSACTION; }
    public Optional<DataVersion> dataVersion() {
        check();
        try { if (connection.isClosed() || connection.getAutoCommit()) throw new IllegalStateException("JDBC snapshot transaction is no longer active"); }
        catch (SQLException failure) { throw new IllegalStateException("Cannot validate JDBC snapshot", failure); }
        return Optional.of(DataVersion.snapshot(version));
    }
    public String version() { return version; }
    private String quoted(String name) { return quote + name + quote; }

    public CloseableIterator<Map<String,GraphValue>> scan(Set<String> columns, Map<String,GraphValue> bindings,
                                                         QueryBudget budget, QueryMetrics metrics) {
        var output = Set.copyOf(columns); var bound = Map.copyOf(bindings);
        validate(output, bound); budget.check();
        var required = new TreeSet<>(output); required.addAll(bound.keySet());
        var names = List.copyOf(required); var keys = bound.keySet().stream().sorted().toList();
        String sql = "SELECT " + (names.isEmpty() ? "1" : String.join(",", names.stream().map(this::quoted).toList())) + " FROM " + quoted(relation);
        if (!keys.isEmpty()) sql += " WHERE " + String.join(" AND ", keys.stream()
                .map(k -> quoted(k) + (bound.get(k) == GraphValue.Null.INSTANCE ? " IS NULL" : " = ?")).toList());
        String statement = sql;
        metrics.increment(TABLE_SCANS); if (!keys.isEmpty()) metrics.increment(SQL_PUSHDOWNS);
        return track(new SourceCursor<Map<String,GraphValue>>(budget, metrics) {
            JdbcStatementPool.Lease lease;
            ResultSet rows;
            boolean healthy = true;
            protected Map<String,GraphValue> fetch() {
                check(); budget.check();
                try {
                    if (lease == null) {
                        lease = statements.acquire(statement, metrics);
                        var query = lease.statement;
                        query.clearParameters(); query.clearWarnings(); query.setFetchSize(options.fetchSize());
                        var remaining = Duration.between(Instant.now(), budget.deadline());
                        long seconds = Math.max(1, remaining.getSeconds() + (remaining.getNano() == 0 ? 0 : 1));
                        query.setQueryTimeout((int)Math.min(Integer.MAX_VALUE, seconds));
                        int parameter = 1;
                        for (String key : keys) if (bound.get(key) != GraphValue.Null.INSTANCE)
                            query.setObject(parameter++, JdbcValues.parameter(bound.get(key)));
                        rows = query.executeQuery();
                    }
                    while (rows.next()) {
                        budget.check(); metrics.increment(TABLE_ROWS);
                        var values = new HashMap<String,GraphValue>();
                        for (int i = 0; i < names.size(); i++)
                            values.put(names.get(i), decode(rows.getString(i + 1), schema.get(names.get(i))));
                        metrics.add(TABLE_VALUES, names.size());
                        // Database collation/coercion can admit extra rows; exact equality stays local.
                        if (!bound.entrySet().stream().allMatch(e -> e.getValue().equals(values.get(e.getKey())))) continue;
                        values.keySet().retainAll(output); return Map.copyOf(values);
                    }
                    return null;
                } catch (SQLException | RuntimeException failure) {
                    healthy = false;
                    throw new IllegalStateException("JDBC read failed", failure);
                }
            }
            protected void release() {
                untrack(this); SQLException failure = null;
                if (rows != null) try { rows.close(); } catch (SQLException e) { healthy = false; failure = e; }
                if (lease != null) try { lease.release(healthy); } catch (SQLException e) {
                    if (failure == null) failure = e; else failure.addSuppressed(e);
                }
                rows = null; lease = null;
                if (failure != null) throw new IllegalStateException("Cannot close JDBC query", failure);
            }
        });
    }
    @Override public TableSource.BatchAccess batchAccess() {
        check(); return new TableSource.BatchAccess(options.batch().maxRequests());
    }
    @Override public CloseableIterator<TableSource.ProbeRow> scanBatch(Set<String> columns,
            List<Map<String,GraphValue>> probes, QueryBudget budget, QueryMetrics metrics) {
        check(); budget.check();
        var request = new io.euphorya.source.support.TableBatchRequest(columns, probes, schema.keySet(), budget, metrics);
        return ownBatch(new JdbcBatchCursor(request, statements, options, relation, quote, schema, this::check, budget, metrics), budget, metrics);
    }
    protected void finish() {
        SQLException failure = null;
        try { statements.close(); } catch (SQLException e) { failure = e; }
        try { connection.rollback(); } catch (SQLException e) { if (failure == null) failure = e; else failure.addSuppressed(e); }
        try { connection.close(); } catch (SQLException e) { if (failure == null) failure = e; else failure.addSuppressed(e); }
        if (failure != null) throw new IllegalStateException("Cannot close JDBC snapshot", failure);
    }
}

