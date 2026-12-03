package io.euphorya.source.support;

import io.euphorya.model.*;
import io.euphorya.source.*;
import java.util.*;

/** Frozen, charged correlated scan bindings. Result rows are not buffered here. */
public final class ScanBatchRequest implements AutoCloseable {
    private List<Map<String,QueryValue>> probes;
    private final QueryMetrics metrics;
    private long bytes;
    public ScanBatchRequest(List<Map<String,QueryValue>> probes, Set<String> variables, QueryBudget budget, QueryMetrics metrics) {
        budget.check();if(probes.size()>64)throw new IllegalArgumentException("At most 64 scan probes");
        long available=Math.min(1L<<20,budget.memoryBytes()-metrics.retainedBytes()),charge=256;
        var copied=new ArrayList<Map<String,QueryValue>>();
        for(var probe:probes){budget.check();
            if(probe.isEmpty()||probe.size()>64||!variables.containsAll(probe.keySet()))throw new IllegalArgumentException("Invalid scan probe bindings");
            var frozen=Map.copyOf(probe);charge=Math.addExact(charge,64+RowMemory.estimate(new QueryRow(frozen)));
            if(charge>available)throw new IllegalStateException("Scan batch metadata budget exceeded");copied.add(frozen);
        }
        if(charge>available)throw new IllegalStateException("Scan batch metadata budget exceeded");
        this.probes=List.copyOf(copied);this.metrics=metrics;bytes=charge;metrics.retainedBytes(metrics.retainedBytes()+charge);
        metrics.increment(QueryMetrics.Counter.RDF_BATCHES);metrics.add(QueryMetrics.Counter.RDF_BATCH_REQUESTS,probes.size());
    }
    public List<Map<String,QueryValue>> probes(){return probes;}
    public void close(){probes=List.of();metrics.retainedBytes(metrics.retainedBytes()-bytes);bytes=0;}
}
