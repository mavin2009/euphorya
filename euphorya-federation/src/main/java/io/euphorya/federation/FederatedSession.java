package io.euphorya.federation;
import io.euphorya.federation.internal.rdf.VirtualRdfDataset;
import io.euphorya.federation.internal.graph.VirtualPropertyGraph;
import io.euphorya.source.*;
import io.euphorya.model.CloseableIterator;
import io.euphorya.model.GraphValue;
import io.euphorya.source.support.ObservedTableSnapshot;
import java.util.*;
/** Explicit source-local snapshot scope. Close results before closing the session.
 * Catalog registration stores metadata only; no external result enters native storage.
 */
public final class FederatedSession implements AutoCloseable {
    public record Table(String sourceId,String relation) {}
    private final Map<Table,TableSource.Snapshot> snapshots;
    private final Catalog catalog;
    private boolean closed;
    private FederatedSession(Catalog catalog,Map<Table,TableSource.Snapshot> snapshots) {this.catalog=catalog;this.snapshots=Map.copyOf(snapshots);}
    public static FederatedSession open(Catalog catalog,Map<Table,TableSource> tables,QueryBudget budget) {
        var snapshots=new LinkedHashMap<Table,TableSource.Snapshot>();
        try {
            for(var mapping:catalog.mappings()) {
                budget.check();var key=new Table(mapping.sourceId(),mapping.relation());
                if(!snapshots.containsKey(key)) {var source=tables.get(key);if(source==null)throw new IllegalArgumentException("Missing table reader: "+key);snapshots.put(key,ObservedTableSnapshot.observe(source.open(budget)));}
            }
            return new FederatedSession(catalog,snapshots);
        }catch(RuntimeException e) {for(var snapshot:snapshots.values())try{snapshot.close();}catch(RuntimeException cleanup){e.addSuppressed(cleanup);}throw e;}
    }
    private void check() {if(closed)throw new IllegalStateException("Federated session closed");}
    public RdfDataset rdf(String name,RdfDataset nativeDataset) {check();return new VirtualRdfDataset(name,catalog,snapshots,nativeDataset);}
    public PropertyGraphSource graph(String name) {check();return new VirtualPropertyGraph(name,catalog,snapshots);}
    /** Correlated source probes inside the same session snapshot used by both graph views. */
    public CloseableIterator<TableSource.ProbeRow> scanBatch(Table table, Set<String> columns,
            List<Map<String,GraphValue>> probes, QueryBudget budget, QueryMetrics metrics) {
        check(); budget.check(); var snapshot = snapshots.get(table);
        if (snapshot == null) throw new IllegalArgumentException("Unknown session table: " + table);
        return snapshot.scanBatch(columns, probes, budget, metrics);
    }
    public Map<Table,TableSource.BatchAccess> batchAccess() {
        check(); var result = new LinkedHashMap<Table,TableSource.BatchAccess>();
        snapshots.forEach((table, snapshot) -> result.put(table, snapshot.batchAccess())); return Map.copyOf(result);
    }
    public Map<Table,TableSource.Consistency> consistency() {check();var result=new LinkedHashMap<Table,TableSource.Consistency>();snapshots.forEach((k,v)->result.put(k,v.consistency()));return Map.copyOf(result);}
    public Map<Table,String> versions() {check();var result=new LinkedHashMap<Table,String>();snapshots.forEach((k,v)->result.put(k,v.version()));return Map.copyOf(result);}
    public Map<Table,TableSource.AccessInfo> access() {check();var result=new LinkedHashMap<Table,TableSource.AccessInfo>();snapshots.forEach((k,v)->result.put(k,v.accessInfo()));return Map.copyOf(result);}
    public Map<Table,TableSource.CardinalityInfo> cardinalities() {check();var result=new LinkedHashMap<Table,TableSource.CardinalityInfo>();snapshots.forEach((k,v)->result.put(k,v.cardinalityInfo()));return Map.copyOf(result);}
    public Map<Table,TableSource.IndexInfo> indexes() {check();var result=new LinkedHashMap<Table,TableSource.IndexInfo>();snapshots.forEach((k,v)->result.put(k,v.indexInfo()));return Map.copyOf(result);}
    public void close() {if(closed)return;closed=true;RuntimeException failure=null;for(var snapshot:snapshots.values())try {snapshot.close();}catch(RuntimeException e){if(failure==null)failure=e;else failure.addSuppressed(e);}if(failure!=null)throw failure;}
}
