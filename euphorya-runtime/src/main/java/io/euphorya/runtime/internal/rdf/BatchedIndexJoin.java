package io.euphorya.runtime.internal.rdf;

import io.euphorya.model.*;
import io.euphorya.source.*;
import io.euphorya.runtime.internal.support.*;
import java.util.*;
import static io.euphorya.source.QueryMetrics.Counter.*;

/** Bounded outer windows with streamed, ordinal-correlated results and exact RDF residuals. */
final class BatchedIndexJoin extends PullCursor {
    private final CloseableIterator<QueryRow> outer;
    private final ScanSource source;
    private final int width;
    private final List<String> keys;
    private final QueryBudget budget;
    private final QueryMetrics metrics;
    private final MemoryAccount memory;
    private final List<QueryRow> window = new ArrayList<>();
    private CloseableIterator<ScanSource.ProbeRow> inner;
    private long bytes;
    BatchedIndexJoin(CloseableIterator<QueryRow> outer, ScanSource source, int width, List<String> keys,
                     QueryBudget budget, QueryMetrics metrics, MemoryAccount memory) {
        super(budget);
        this.outer=outer;this.source=source;this.width=Math.min(width,source.maxBatchSize());
        this.keys=keys;this.budget=budget;this.metrics=metrics;this.memory=memory;
        if(this.width<1||this.width>64||keys.isEmpty())throw new IllegalArgumentException("Invalid batch join");
    }
    protected QueryRow fetch() {
        while(true) {
            budget.check();
            if(inner!=null) {
                while(inner.hasNext()) {
                    var candidate=inner.next();
                    if(candidate.requestIndex()>=window.size())throw new IllegalStateException("Invalid batch result ordinal");
                    var right=candidate.row();
                    if(!right.values().keySet().equals(source.variables())
                            ||right.values().values().stream().anyMatch(v->!(v instanceof Term)))
                        throw new IllegalStateException("BGP batch must return fully-bound RDF terms");
                    metrics.add(SCAN_VALUES,right.values().size());metrics.increment(JOIN_CANDIDATES);
                    var left=window.get(candidate.requestIndex());
                    if(keys.stream().allMatch(k->Objects.equals(left.values().get(k),right.values().get(k)))) {
                        var merged=new HashMap<>(left.values());merged.putAll(right.values());return new QueryRow(merged);
                    }
                }
                inner.close();inner=null;
            }
            window.clear();memory.release(bytes);bytes=0;
            // Stop after the row that fills the allowance; no read-ahead row is lost.
            long allowance=Math.min(1L<<20,budget.memoryBytes()/8);
            while(window.size()<width && (window.isEmpty()||bytes<allowance) && outer.hasNext()) {
                budget.check();var row=outer.next();bytes+=memory.retain(row);window.add(row);
                metrics.increment(BATCH_JOIN_INPUT_ROWS);
            }
            if(window.isEmpty())return null;
            var probes=new ArrayList<Map<String,QueryValue>>();
            for(var row:window) {
                var probe=new HashMap<String,QueryValue>();
                for(var key:keys)probe.put(key,row.values().get(key));
                probes.add(Map.copyOf(probe));
            }
            inner=source.openBatch(probes,budget,metrics);
        }
    }
    protected void release() {
        try {if(inner!=null)inner.close();}
        finally {try {outer.close();}finally {inner=null;window.clear();memory.release(bytes);bytes=0;}}
    }
}
