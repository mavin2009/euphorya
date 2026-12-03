package io.euphorya.engine;

import io.euphorya.engine.internal.materialize.ResultCache;
import io.euphorya.model.*;
import io.euphorya.runtime.QueryExecution;
import io.euphorya.source.*;
import java.util.*;

/** Thread-confined lease over a complete result bag, also usable as an indexed ScanSource.
 * Lookup is exact value matching over the final projected result (after DISTINCT/LIMIT), not a
 * rewritten WHERE clause. SPARQL UNBOUND never matches; explicit Cypher Null remains a value.
 * A lease retains source validation; close it before closing its source session.
 */
public final class MaterializedResult implements ScanSource, AutoCloseable {
    private final ResultCache.Handle handle;
    MaterializedResult(ResultCache.Handle handle) { this.handle = handle; }
    public long rowCount() { return handle.rowCount(); }
    public Set<String> indexedVariables() { return handle.indexedVariables(); }
    @Override public Set<String> variables() { return handle.variables(); }
    @Override public Set<String> lookupVariables() { return variables(); }
    @Override public double lookupSetupCost(String variable) { return indexedVariables().contains(variable) ? 0 : rowCount(); }
    @Override public Statistics statistics() { return handle.statistics(); }
    @Override public CloseableIterator<QueryRow> open(Map<String,QueryValue> bindings, QueryBudget budget, QueryMetrics metrics) {
        return handle.open(bindings, budget, metrics);
    }
    public QueryExecution lookup(Map<String,QueryValue> bindings, QueryBudget budget) {
        var metrics = new QueryMetrics(); return new QueryExecution(open(bindings, budget, metrics), metrics);
    }
    @Override public void close() { handle.close(); }
}
