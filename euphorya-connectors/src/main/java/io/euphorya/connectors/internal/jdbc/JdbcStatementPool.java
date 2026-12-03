package io.euphorya.connectors.internal.jdbc;

import io.euphorya.source.QueryMetrics;
import java.sql.*;
import java.util.*;
import static io.euphorya.source.QueryMetrics.Counter.*;

/** Snapshot-local, thread-confined statement leases. No ResultSet or result data enters the idle cache. */
final class JdbcStatementPool implements AutoCloseable {
    private final Connection connection;
    private final int capacity;
    private final boolean reuse;
    private final Deque<Lease> idle = new ArrayDeque<>();
    private final Set<Lease> active = Collections.newSetFromMap(new IdentityHashMap<>());
    private boolean closed;

    JdbcStatementPool(Connection connection, int capacity, boolean reuse) {
        this.connection = connection;
        this.capacity = capacity;
        this.reuse = reuse;
    }

    Lease acquire(String sql, QueryMetrics metrics) throws SQLException {
        if (closed) throw new IllegalStateException("JDBC statement pool is closed");
        for (var iterator = idle.iterator(); iterator.hasNext();) {
            var lease = iterator.next();
            if (lease.sql.equals(sql)) {
                iterator.remove();
                active.add(lease);
                metrics.increment(SQL_STATEMENT_REUSES);
                return lease;
            }
        }
        if (active.size() + idle.size() >= capacity) {
            if (idle.isEmpty()) throw new IllegalStateException("JDBC active-statement limit exceeded");
            var oldest = idle.removeFirst();
            oldest.statement.close();
            metrics.increment(SQL_STATEMENT_EVICTIONS);
        }
        metrics.increment(SQL_PREPARES);
        var statement = connection.prepareStatement(sql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
        var lease = new Lease(sql, statement);
        active.add(lease);
        return lease;
    }

    final class Lease {
        private final String sql;
        final PreparedStatement statement;
        Lease(String sql, PreparedStatement statement) { this.sql = sql; this.statement = statement; }
        void release(boolean healthy) throws SQLException {
            if (!active.remove(this)) return;
            if (!closed && reuse && healthy) idle.addLast(this);
            else statement.close();
        }
    }

    @Override public void close() throws SQLException {
        if (closed) return;
        closed = true;
        SQLException failure = null;
        var all = new ArrayList<>(idle); all.addAll(active);
        idle.clear(); active.clear();
        for (var lease : all) {
            try { lease.statement.close(); }
            catch (SQLException e) { if (failure == null) failure = e; else failure.addSuppressed(e); }
        }
        if (failure != null) throw failure;
    }
}
