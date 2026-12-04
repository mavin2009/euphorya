package io.euphorya.runtime.internal.support;
import io.euphorya.runtime.*;

import io.euphorya.model.QueryRow;
import io.euphorya.model.Term;
import io.euphorya.model.GraphValue;
import io.euphorya.source.QueryMetrics;

/** Conservative accounting for retained hash/distinct/memo rows, not a JVM RSS measurement. */
public final class MemoryAccount {
    private final long limit;
    private final QueryMetrics metrics;
    public MemoryAccount(long limit, QueryMetrics metrics) { this.limit = limit; this.metrics = metrics; }
    public long retain(QueryRow row) {return retain(row,0);}
    /** Include operator-owned decoded keys and containers alongside a retained row. */
    public long retain(QueryRow row,long additionalBytes) {
        if(additionalBytes<0)throw new IllegalArgumentException("Negative retained state");
        long bytes = Math.addExact(estimate(row),additionalBytes);
        if (bytes > limit - metrics.retainedBytes())
            throw new IllegalStateException("Query retained-memory budget exceeded; disk spill is not implemented");
        metrics.retainedBytes(metrics.retainedBytes() + bytes); return bytes;
    }
    /** Optional memo state may be bypassed without failing the query. */
    public long tryRetain(QueryRow row, long allowance) {
        long bytes = estimate(row);
        if (bytes > allowance || bytes > limit - metrics.retainedBytes()) return -1;
        metrics.retainedBytes(metrics.retainedBytes() + bytes); return bytes;
    }
    public static long estimate(QueryRow row) { return io.euphorya.source.support.RowMemory.estimate(row); }
    public void release(long bytes) { metrics.retainedBytes(metrics.retainedBytes() - bytes); }
}
