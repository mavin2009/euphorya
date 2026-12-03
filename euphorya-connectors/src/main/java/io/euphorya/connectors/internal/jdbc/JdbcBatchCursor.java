package io.euphorya.connectors.internal.jdbc;

import io.euphorya.connectors.JdbcConnector;
import io.euphorya.connectors.internal.shared.TableSnapshotBase;
import io.euphorya.model.GraphValue;
import io.euphorya.source.*;
import io.euphorya.source.support.SourceCursor;
import io.euphorya.source.support.TableBatchRequest;
import java.sql.*;
import java.time.*;
import java.util.*;
import static io.euphorya.source.QueryMetrics.Counter.*;

/** Bounded UNION ALL reads with explicit request ordinals; no join-result buffering. */
final class JdbcBatchCursor extends SourceCursor<TableSource.ProbeRow> {
    private record Chunk(String sql, List<GraphValue> parameters, int size) {}
    private final TableBatchRequest request;
    private final JdbcStatementPool statements;
    private final JdbcConnector.Options options;
    private final String relation, quote;
    private final Map<String,TableSource.Type> schema;
    private final Runnable check;
    private final QueryBudget budget;
    private final QueryMetrics metrics;
    private List<String> names;
    private JdbcStatementPool.Lease lease;
    private ResultSet rows;
    private int offset, chunkSize;
    private boolean healthy = true;

    JdbcBatchCursor(TableBatchRequest request, JdbcStatementPool statements, JdbcConnector.Options options,
                    String relation, String quote, Map<String,TableSource.Type> schema, Runnable check,
                    QueryBudget budget, QueryMetrics metrics) {
        super(budget, metrics);
        this.request = request; this.statements = statements; this.options = options;
        this.relation = relation; this.quote = quote; this.schema = schema; this.check = check;
        this.budget = budget; this.metrics = metrics;
        var required = new TreeSet<>(request.columns());
        request.probes().forEach(probe -> required.addAll(probe.keySet()));
        names = List.copyOf(required);
    }
    private String quoted(String value) { return quote + value + quote; }
    private Chunk chunk() {
        var sql = new StringBuilder(); var parameters = new ArrayList<GraphValue>(); int size = 0;
        var limits = options.batch();
        while (offset + size < request.probes().size() && size < limits.maxRequests()) {
            budget.check(); var probe = request.probes().get(offset + size);
            var predicates = new ArrayList<String>(); var values = new ArrayList<GraphValue>();
            for (String key : new TreeSet<>(probe.keySet())) {
                var value = probe.get(key);
                predicates.add(quoted(key) + (value == GraphValue.Null.INSTANCE ? " IS NULL" : " = ?"));
                if (value != GraphValue.Null.INSTANCE) values.add(value);
            }
            String branch = "SELECT " + size + "," + String.join(",", names.stream().map(this::quoted).toList())
                    + " FROM " + quoted(relation) + " WHERE " + String.join(" AND ", predicates);
            String separator = size == 0 ? "" : " UNION ALL ";
            if (parameters.size() + values.size() > limits.maxParameters()
                    || (long)sql.length() + separator.length() + branch.length() > limits.maxSqlChars()) {
                if (size == 0) throw new IllegalArgumentException("One probe exceeds JDBC parameter/SQL limits");
                break;
            }
            sql.append(separator).append(branch); parameters.addAll(values); size++;
        }
        return new Chunk(sql.toString(), List.copyOf(parameters), size);
    }
    @Override protected TableSource.ProbeRow fetch() {
        check.run(); budget.check();
        try {
            while (true) {
                if (rows == null) {
                    if (offset == request.probes().size()) return null;
                    var chunk = chunk(); chunkSize = chunk.size();
                    lease = statements.acquire(chunk.sql(), metrics); healthy = true;
                    var query = lease.statement;
                    query.clearParameters(); query.clearWarnings(); query.setFetchSize(options.fetchSize());
                    var remaining = Duration.between(Instant.now(), budget.deadline());
                    long seconds = Math.max(1, remaining.getSeconds() + (remaining.getNano() == 0 ? 0 : 1));
                    query.setQueryTimeout((int)Math.min(Integer.MAX_VALUE, seconds));
                    for (int i = 0; i < chunk.parameters().size(); i++)
                        query.setObject(i + 1, JdbcValues.parameter(chunk.parameters().get(i)));
                    budget.check();
                    metrics.increment(TABLE_SCANS); metrics.increment(SQL_PUSHDOWNS); metrics.increment(SQL_BATCH_READS);
                    rows = query.executeQuery();
                }
                while (rows.next()) {
                    budget.check(); metrics.increment(TABLE_ROWS);
                    int ordinal = rows.getInt(1);
                    if (rows.wasNull() || ordinal < 0 || ordinal >= chunkSize)
                        throw new IllegalStateException("Invalid JDBC batch request ordinal");
                    var values = new HashMap<String,GraphValue>();
                    for (int i = 0; i < names.size(); i++)
                        values.put(names.get(i), TableSnapshotBase.decode(rows.getString(i + 2), schema.get(names.get(i))));
                    metrics.add(TABLE_VALUES, names.size());
                    var probe = request.probes().get(offset + ordinal);
                    if (!probe.entrySet().stream().allMatch(e -> e.getValue().equals(values.get(e.getKey())))) continue;
                    values.keySet().retainAll(request.columns());
                    return new TableSource.ProbeRow(offset + ordinal, values);
                }
                closeCurrent(); offset += chunkSize;
            }
        } catch (SQLException | RuntimeException failure) {
            healthy = false;
            throw new IllegalStateException("JDBC batch read failed", failure);
        }
    }
    private void closeCurrent() throws SQLException {
        var result = rows; var current = lease; rows = null; lease = null;
        SQLException failure = null;
        if (result != null) try { result.close(); } catch (SQLException e) { healthy = false; failure = e; }
        if (current != null) try { current.release(healthy); } catch (SQLException e) {
            if (failure == null) failure = e; else failure.addSuppressed(e);
        }
        if (failure != null) throw failure;
    }
    @Override protected void release() {
        try { closeCurrent(); }
        catch (SQLException failure) { throw new IllegalStateException("Cannot close JDBC batch", failure); }
        finally { names = List.of(); request.close(); }
    }
}
