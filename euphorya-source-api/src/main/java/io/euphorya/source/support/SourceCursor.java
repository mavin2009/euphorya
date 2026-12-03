package io.euphorya.source.support;
import io.euphorya.source.*;
import io.euphorya.model.CloseableIterator;
import java.util.NoSuchElementException;
import static io.euphorya.source.QueryMetrics.Counter.*;
/** Lazy source cursor with cancellation and deterministic ownership. Null means EOF. */
public abstract class SourceCursor<T> implements CloseableIterator<T> {
    private final QueryBudget budget; private final QueryMetrics metrics;
    private boolean closed; private T next;
    protected SourceCursor(QueryBudget budget, QueryMetrics metrics) {
        this.budget=budget; this.metrics=metrics; metrics.increment(CURSORS_OPENED);
    }
    protected abstract T fetch();
    protected abstract void release();
    public final boolean hasNext() {
        if(closed) return false;
        try { budget.check(); if(next==null) next=fetch(); if(next==null) close(); return next!=null; }
        catch(RuntimeException e) { try {close();} catch(RuntimeException cleanup) {e.addSuppressed(cleanup);} throw e; }
    }
    public final T next() { if(!hasNext()) throw new NoSuchElementException(); var result=next; next=null; return result; }
    public final void close() { if(!closed) {closed=true;next=null;try {release();} finally {metrics.increment(CURSORS_CLOSED);}} }
}
