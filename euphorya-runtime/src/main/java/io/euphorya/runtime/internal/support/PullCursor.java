package io.euphorya.runtime.internal.support;
import io.euphorya.runtime.*;

import io.euphorya.model.CloseableIterator;
import io.euphorya.model.QueryRow;
import io.euphorya.source.QueryBudget;
import java.util.NoSuchElementException;

/** Lazy operator base: null from fetch means EOF; failures close owned children. */
public abstract class PullCursor implements CloseableIterator<QueryRow> {
    private final QueryBudget budget;
    private boolean closed;
    private QueryRow next;
    protected PullCursor(QueryBudget budget) { this.budget = budget; }
    protected abstract QueryRow fetch();
    protected abstract void release();
    @Override public final boolean hasNext() {
        if (closed) return false;
        try {
            budget.check();
            if (next == null) next = fetch();
            if (next == null) close();
            return next != null;
        } catch (RuntimeException failure) {
            try { close(); } catch (RuntimeException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }
    @Override public final QueryRow next() {
        if (!hasNext()) throw new NoSuchElementException();
        var result = next; next = null; return result;
    }
    @Override public final void close() { if (!closed) { closed = true; next = null; release(); } }
}
