package io.euphorya.source.support;

import io.euphorya.model.GraphValue;
import io.euphorya.source.*;
import java.util.*;

/** Bounded, frozen probe metadata owned by a batch cursor; does not buffer result rows. */
public final class TableBatchRequest implements AutoCloseable {
    public static final int MAX_REQUESTS = 64;
    private Set<String> columns;
    private List<Map<String, GraphValue>> probes;
    private final QueryMetrics metrics;
    private long bytes;

    public TableBatchRequest(Set<String> columns, List<Map<String, GraphValue>> probes, Set<String> schema,
                             QueryBudget budget, QueryMetrics metrics) {
        budget.check();
        if (probes.size() > MAX_REQUESTS || columns.size() > 256)
            throw new IllegalArgumentException("Batch permits at most 64 probes and 256 output columns");
        long available = Math.min(1L << 20, budget.memoryBytes() - metrics.retainedBytes());
        long charge = 256;
        var output = new HashSet<String>();
        for (String column : columns) {
            if (!schema.contains(column)) throw new IllegalArgumentException("Unknown source column");
            charge += 48L + 2L * column.length();
            requireSpace(charge, available); output.add(column);
        }
        var frozen = new ArrayList<Map<String, GraphValue>>();
        for (var probe : probes) {
            budget.check();
            if (probe.isEmpty() || probe.size() > 64)
                throw new IllegalArgumentException("Each probe requires 1 to 64 equality bindings");
            charge += 64; requireSpace(charge, available);
            var copy = new HashMap<String, GraphValue>();
            for (var entry : probe.entrySet()) {
                String column = entry.getKey(); var value = Objects.requireNonNull(entry.getValue());
                if (!schema.contains(column)) throw new IllegalArgumentException("Unknown source column");
                long valueBytes = switch (value) {
                    case GraphValue.Text text -> 48L + 2L * text.value().length();
                    case GraphValue.Decimal d -> 64L+2L*d.lexical().length();case GraphValue.Integer ignored -> 32L;
                    case GraphValue.Bool ignored -> 32L;
                    case GraphValue.Null ignored -> 16L;
                    case GraphValue.Floating number -> {
                        if (!Double.isFinite(number.value())) throw new IllegalArgumentException("Finite scalar binding required");
                        yield 32L;
                    }
                    default -> throw new IllegalArgumentException("Scalar table binding required");
                };
                charge += 128L + 2L * column.length() + valueBytes;
                requireSpace(charge, available); copy.put(column, value);
            }
            frozen.add(Map.copyOf(copy));
        }
        requireSpace(charge, available); budget.check();
        this.columns = Set.copyOf(output); this.probes = List.copyOf(frozen);
        this.metrics = metrics; bytes = charge;
        metrics.retainedBytes(metrics.retainedBytes() + charge);
        metrics.increment(QueryMetrics.Counter.TABLE_BATCHES);
        metrics.add(QueryMetrics.Counter.TABLE_BATCH_REQUESTS, probes.size());
    }
    private static void requireSpace(long bytes, long available) {
        if (bytes > available) throw new IllegalStateException("Table batch request budget exceeded");
    }
    public Set<String> columns() { return columns; }
    public List<Map<String, GraphValue>> probes() { return probes; }
    @Override public void close() {
        columns = Set.of(); probes = List.of();
        metrics.retainedBytes(metrics.retainedBytes() - bytes); bytes = 0;
    }
}
