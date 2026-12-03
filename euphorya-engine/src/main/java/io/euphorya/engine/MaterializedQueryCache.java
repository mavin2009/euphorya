package io.euphorya.engine;

import io.euphorya.engine.internal.materialize.ResultCache;
import io.euphorya.algebra.QueryRequest;
import io.euphorya.runtime.QueryExecution;
import io.euphorya.source.*;
import java.util.Set;
import java.util.function.Supplier;

/** Thread-safe cache owner. Entries contain detached rows, never engines, connections or source cursors.
 * Close materialized results/cursors to release leases; pinned bytes remain charged through eviction.
 */
public final class MaterializedQueryCache implements AutoCloseable {
    private final ResultCache cache;
    public MaterializedQueryCache() { this(MaterializationPolicy.defaults()); }
    public MaterializedQueryCache(MaterializationPolicy policy) { cache = new ResultCache(policy); }
    MaterializedResult acquire(QueryRequest request, DataVersion version, Set<String> variables,
            Supplier<QueryExecution> execute, Runnable validate, QueryBudget budget) {
        return new MaterializedResult(cache.acquire(request, version, variables, execute, validate, budget));
    }
    public record Stats(int entries, long retainedBytes, long reservedBytes, long peakBytes, int activeBuilds,
            int waiting, long pins, long hits, long builds, long evictions, long rejections,
            long indexBuilds, long indexFallbacks, long indexLookups, long examinedRows) {}
    public Stats stats() { return cache.stats(); }
    /** Invalidates pending publications too. Existing leased snapshots remain charged and usable. */
    public void clear() { cache.clear(); }
    @Override public void close() { cache.close(); }
}
