package io.euphorya.source.support;

import io.euphorya.model.CloseableIterator;
import io.euphorya.model.GraphValue;
import io.euphorya.source.PlanningVersion;
import io.euphorya.source.QueryBudget;
import io.euphorya.source.QueryMetrics;
import io.euphorya.source.TableSource;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;

import static io.euphorya.source.QueryMetrics.Counter.*;

/**
 * Thread-confined owner of a table snapshot and constant-sized complete-scan cardinality evidence.
 * Observes ordinary query reads only; retains no rows, binding values, samples or per-query histories.
 */
public final class ObservedTableSnapshot extends AbstractTableSnapshot {
    private final TableSource.Snapshot delegate;
    private final String snapshot;
    private OptionalLong exactRows = OptionalLong.empty();
    private long revision, completed, discarded;
    private boolean inconsistent;

    private ObservedTableSnapshot(TableSource.Snapshot delegate) {
        super(delegate.schema());
        this.delegate = delegate;
        snapshot = Objects.requireNonNull(delegate.version());
    }

    /** Takes ownership, including cleanup if construction fails. Wrapping an observed owner is idempotent. */
    public static TableSource.Snapshot observe(TableSource.Snapshot delegate) {
        Objects.requireNonNull(delegate);
        if (delegate instanceof ObservedTableSnapshot) return delegate;
        try { return new ObservedTableSnapshot(delegate); }
        catch (RuntimeException failure) {
            try { delegate.close(); } catch (RuntimeException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    @Override protected void check() {
        super.check();
        if (inconsistent) throw new IllegalStateException("Source cardinality changed inside a pinned snapshot");
    }
    @Override public java.util.Optional<io.euphorya.source.DataVersion> dataVersion() { check(); return delegate.dataVersion(); }
    @Override public String version() { check(); return snapshot; }
    @Override public PlanningVersion planningVersion() {
        check();
        var sourceVersion = delegate.planningVersion();
        return revision == 0 ? sourceVersion : new PlanningVersion(snapshot, revision, List.of(sourceVersion));
    }
    @Override public TableSource.Consistency consistency() { check(); return delegate.consistency(); }
    @Override public long estimatedRows() { check(); return exactRows.isPresent() ? exactRows.getAsLong() : delegate.estimatedRows(); }
    @Override public TableSource.CardinalityInfo cardinalityInfo() { check(); return new TableSource.CardinalityInfo(exactRows, completed, discarded); }
    @Override public TableSource.IndexInfo indexInfo() { check(); return delegate.indexInfo(); }
    @Override public Set<String> indexedColumns() { check(); return delegate.indexedColumns(); }
    @Override public Set<String> lookupColumns() { check(); return delegate.lookupColumns(); }
    @Override public TableSource.AccessInfo accessInfo() { check(); return delegate.accessInfo(); }
    @Override public double lookupSetupCost(String column) { check(); return delegate.lookupSetupCost(column); }
    @Override public double estimatedLookupRows(String column) { check(); return delegate.estimatedLookupRows(column); }

    private void publish(long count, QueryMetrics metrics) {
        check();
        if (!snapshot.equals(delegate.version()) || exactRows.isPresent() && exactRows.getAsLong() != count) {
            inconsistent = true;
            throw new IllegalStateException("Source cardinality changed inside a pinned snapshot");
        }
        long previous = estimatedRows();
        exactRows = OptionalLong.of(count);
        completed = increment(completed);
        metrics.increment(SOURCE_CARDINALITY_COMPLETIONS);
        if (previous != count) {
            revision = Math.incrementExact(revision);
            metrics.increment(SOURCE_CARDINALITY_PUBLICATIONS);
        }
    }
    private static long increment(long count) { return count == Long.MAX_VALUE ? count : count + 1; }

    @Override public CloseableIterator<Map<String, GraphValue>> scan(Set<String> columns, Map<String, GraphValue> equalities,
                                                                     QueryBudget budget, QueryMetrics metrics) {
        var output = Set.copyOf(columns); var bindings = Map.copyOf(equalities);
        validate(output, bindings); budget.check();
        var input = delegate.scan(output, bindings, budget, metrics);
        boolean observe = bindings.isEmpty();
        return track(new SourceCursor<Map<String, GraphValue>>(budget, metrics) {
            long count;
            boolean eof;
            @Override protected Map<String, GraphValue> fetch() {
                check();
                if (!input.hasNext()) { eof = true; return null; }
                var row = input.next();
                if (observe) count = Math.incrementExact(count);
                return row;
            }
            @Override protected void release() {
                untrack(this);
                boolean published = false;
                try {
                    input.close();
                    if (observe && eof) {
                        budget.check();
                        publish(count, metrics);
                        published = true;
                    }
                } finally {
                    if (observe && !published) {
                        discarded = increment(discarded);
                        metrics.increment(SOURCE_CARDINALITY_DISCARDS);
                    }
                }
            }
        });
    }
    @Override public TableSource.BatchAccess batchAccess() { check(); return delegate.batchAccess(); }
    @Override public CloseableIterator<TableSource.ProbeRow> scanBatch(Set<String> columns,
            List<Map<String,GraphValue>> probes, QueryBudget budget, QueryMetrics metrics) {
        check(); budget.check();
        // Every probe is filtered. Its completion is not a table cardinality observation.
        return ownBatch(delegate.scanBatch(columns, probes, budget, metrics), budget, metrics);
    }
    @Override protected void finish() { delegate.close(); }
}
