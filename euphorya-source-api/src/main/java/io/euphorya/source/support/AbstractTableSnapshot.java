package io.euphorya.source.support;
import io.euphorya.source.*;
import io.euphorya.model.*;
import java.util.*;
/** Shared cursor ownership for thread-confined source snapshots. */
public abstract class AbstractTableSnapshot implements TableSource.Snapshot {
    protected final Map<String,TableSource.Type> schema;
    private final Set<CloseableIterator<?>> cursors=new HashSet<>();
    private boolean closed;
    protected AbstractTableSnapshot(Map<String,TableSource.Type> schema) { this.schema=Map.copyOf(schema); }
    public Map<String,TableSource.Type> schema() { return schema; }
    protected void check() { if(closed) throw new IllegalStateException("Table snapshot is closed"); }
    protected void validate(Set<String> columns,Map<String,GraphValue> bindings) {
        check(); if(!schema.keySet().containsAll(columns)||!schema.keySet().containsAll(bindings.keySet()))
            throw new IllegalArgumentException("Unknown source column");
    }
    protected <T extends CloseableIterator<?>> T track(T cursor) { cursors.add(cursor);return cursor; }
    protected void untrack(CloseableIterator<?> cursor) { cursors.remove(cursor); }
    @Override public CloseableIterator<TableSource.ProbeRow> scanBatch(Set<String> columns,
            List<Map<String,GraphValue>> probes, QueryBudget budget, QueryMetrics metrics) {
        check(); budget.check();
        return ownBatch(TableSource.Snapshot.super.scanBatch(columns, probes, budget, metrics), budget, metrics);
    }
    /** Transfer ownership of a batch cursor into this snapshot, including unopened cursors. */
    protected CloseableIterator<TableSource.ProbeRow> ownBatch(CloseableIterator<TableSource.ProbeRow> input,
                                                              QueryBudget budget, QueryMetrics metrics) {
        return track(new SourceCursor<TableSource.ProbeRow>(budget, metrics) {
            protected TableSource.ProbeRow fetch() { check(); return input.hasNext() ? input.next() : null; }
            protected void release() { untrack(this); input.close(); }
        });
    }
    protected void finish() {}
    public void close() {
        if(closed) return; closed=true; RuntimeException failure=null;
        for(var cursor:List.copyOf(cursors)) try {cursor.close();} catch(RuntimeException e) {if(failure==null)failure=e;else failure.addSuppressed(e);}
        try {finish();} catch(RuntimeException e) {if(failure==null)failure=e;else failure.addSuppressed(e);}
        if(failure!=null) throw failure;
    }
}
