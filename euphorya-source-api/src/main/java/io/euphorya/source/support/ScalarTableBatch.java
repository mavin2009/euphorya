package io.euphorya.source.support;

import io.euphorya.model.*;
import io.euphorya.source.*;
import java.util.*;

/** Portable batch fallback: one lazy scalar cursor at a time, preserving per-request bags. */
public final class ScalarTableBatch {
    private ScalarTableBatch() {}
    public static CloseableIterator<TableSource.ProbeRow> open(TableSource.Snapshot source, Set<String> columns,
            List<Map<String, GraphValue>> probes, QueryBudget budget, QueryMetrics metrics) {
        var request = new TableBatchRequest(columns, probes, source.schema().keySet(), budget, metrics);
        return new SourceCursor<TableSource.ProbeRow>(budget, metrics) {
            int index;
            CloseableIterator<Map<String, GraphValue>> input;
            protected TableSource.ProbeRow fetch() {
                while (index < request.probes().size()) {
                    budget.check();
                    var probe = request.probes().get(index);
                    if (input == null) {
                        var required = new HashSet<>(request.columns()); required.addAll(probe.keySet());
                        input = source.scan(required, probe, budget, metrics);
                    }
                    while (input.hasNext()) {
                        var row = input.next(); budget.check();
                        // A source may only push down a conservative superset of the exact equalities.
                        if (!probe.entrySet().stream().allMatch(e -> e.getValue().equals(row.get(e.getKey())))) continue;
                        var output = new HashMap<String, GraphValue>();
                        for (String column : request.columns()) output.put(column, Objects.requireNonNull(row.get(column)));
                        return new TableSource.ProbeRow(index, output);
                    }
                    input.close(); input = null; index++;
                }
                return null;
            }
            protected void release() {
                try { if (input != null) input.close(); }
                finally { input = null; request.close(); }
            }
        };
    }
}
