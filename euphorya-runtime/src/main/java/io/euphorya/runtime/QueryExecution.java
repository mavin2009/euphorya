package io.euphorya.runtime;

import io.euphorya.model.CloseableIterator;
import io.euphorya.model.QueryRow;
import io.euphorya.source.QueryMetrics;
import static io.euphorya.source.QueryMetrics.Counter.RESULT_ROWS;

/** Owns an executed cursor; metrics remain readable after close. */
public final class QueryExecution implements CloseableIterator<QueryRow> {
    private final CloseableIterator<QueryRow> cursor;
    private final QueryMetrics metrics;
    private boolean closed;
    public QueryExecution(CloseableIterator<QueryRow> cursor, QueryMetrics metrics) { this.cursor = cursor; this.metrics = metrics; }
    public QueryMetrics metrics() { return metrics; }
    @Override public boolean hasNext() {
        if (closed) return false;
        try { if (cursor.hasNext()) return true; close(); return false; }
        catch (RuntimeException e) { close(); throw e; }
    }
    @Override public QueryRow next() {
        if (!hasNext()) throw new java.util.NoSuchElementException();
        try { var row = cursor.next(); metrics.increment(RESULT_ROWS); return row; }
        catch (RuntimeException e) { close(); throw e; }
    }
    @Override public void close() { if (!closed) { closed = true; cursor.close(); } }
}
