package io.euphorya.source.internal.projection;
import io.euphorya.source.*;

import io.euphorya.model.*;
import java.util.*;

/** Safe projection fallback for sources that cannot prune inside their reader. */
public final class ProjectedScanSource implements ScanSource {
    private final ScanSource input;
    private final Set<String> variables, lookupVariables;
    private final Statistics statistics;
    public static ScanSource create(ScanSource input, Set<String> required) {
        var copy = Set.copyOf(required);
        if (!input.variables().containsAll(copy)) throw new IllegalArgumentException("Unknown projected variable");
        return copy.equals(input.variables()) ? input : new ProjectedScanSource(input,copy);
    }
    private ProjectedScanSource(ScanSource input, Set<String> variables) {
        this.input = input; this.variables = variables;
        var keys = new HashSet<>(input.lookupVariables()); keys.retainAll(variables); lookupVariables = Set.copyOf(keys);
        var stats = input.statistics(); var ndv = new HashMap<>(stats.distinct()); ndv.keySet().retainAll(variables);
        statistics = new Statistics(stats.estimatedRows(),ndv);
    }
    @Override public Set<String> variables() { return variables; }
    @Override public Set<String> lookupVariables() { return lookupVariables; }
    @Override public Statistics statistics() { return statistics; }
    @Override public double scanCost() {return input.scanCost();}
    @Override public double lookupSetupCost(String variable) { return input.lookupSetupCost(variable); }
    @Override public double lookupCost(String variable) { return input.lookupCost(variable); }
    @Override public int maxBatchSize() { return input.maxBatchSize(); }
    @Override public double batchLookupCost(String variable) { return input.batchLookupCost(variable); }
    @Override public CloseableIterator<ProbeRow> openBatch(List<Map<String,QueryValue>> probes, QueryBudget budget, QueryMetrics metrics) {
        for (var probe : probes) if (!variables.containsAll(probe.keySet())) throw new IllegalArgumentException("Binding outside projected schema");
        var cursor = input.openBatch(probes,budget,metrics);
        return new io.euphorya.source.support.SourceCursor<ProbeRow>(budget,metrics) {
            protected ProbeRow fetch() {
                if (!cursor.hasNext()) return null;
                var result = cursor.next();var values = new HashMap<>(result.row().values());values.keySet().retainAll(variables);
                return new ProbeRow(result.requestIndex(),new QueryRow(values));
            }
            protected void release() { cursor.close(); }
        };
    }
    @Override public CloseableIterator<QueryRow> open(Map<String,QueryValue> bindings, QueryBudget budget, QueryMetrics metrics) {
        budget.check();
        var fixed = Map.copyOf(bindings);
        if (!variables.containsAll(fixed.keySet())) throw new IllegalArgumentException("Binding outside projected schema");
        var cursor = input.open(fixed,budget,metrics);
        return new CloseableIterator<>() {
            private boolean closed;
            @Override public boolean hasNext() {
                if (closed) return false;
                try { budget.check(); if (cursor.hasNext()) return true; close(); return false; }
                catch (RuntimeException failure) { fail(failure); throw failure; }
            }
            @Override public QueryRow next() {
                if (!hasNext()) throw new NoSuchElementException();
                try {
                    var values = new HashMap<>(cursor.next().values()); values.keySet().retainAll(variables);
                    return new QueryRow(values);
                } catch (RuntimeException failure) { fail(failure); throw failure; }
            }
            private void fail(RuntimeException failure) {
                try { close(); } catch (RuntimeException cleanup) { failure.addSuppressed(cleanup); }
            }
            @Override public void close() { if (!closed) { closed = true; cursor.close(); } }
        };
    }
}
