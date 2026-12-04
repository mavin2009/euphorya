package io.euphorya.runtime.internal.rdf;
import io.euphorya.runtime.internal.support.PullCursor;
import io.euphorya.runtime.internal.support.MemoryAccount;
import io.euphorya.runtime.*;

import io.euphorya.model.*;
import io.euphorya.source.*;
import java.util.*;
import java.util.function.*;
import static io.euphorya.source.QueryMetrics.Counter.JOIN_CANDIDATES;

/** Streaming RDF solution compatibility, preserving bags and absent bindings.
 * The right factory must evaluate its algebra independently. Bindings may restrict a
 * fully bound scan, but must never be injected into a nested OPTIONAL subtree.
 */
final class CompatibilityJoin extends PullCursor {
    private final Supplier<CloseableIterator<QueryRow>> left;
    private final Function<QueryRow,CloseableIterator<QueryRow>> right;
    private final boolean optional;
    private final java.util.Optional<io.euphorya.algebra.RdfExpression> condition;
    private final QueryBudget budget;
    private final QueryMetrics metrics;
    private final MemoryAccount memory;
    private CloseableIterator<QueryRow> outer, inner;
    private QueryRow row;
    private long bytes;
    private boolean matched;
    CompatibilityJoin(Supplier<CloseableIterator<QueryRow>> left,
                      Function<QueryRow,CloseableIterator<QueryRow>> right, boolean optional,
                      QueryBudget budget, QueryMetrics metrics, MemoryAccount memory, java.util.Optional<io.euphorya.algebra.RdfExpression> condition) {
        super(budget); this.condition=condition; this.left=left; this.right=right; this.optional=optional;
        this.budget=budget; this.metrics=metrics; this.memory=memory;
    }
    @Override protected QueryRow fetch() {
        if (outer==null) outer=left.get();
        while (true) {
            budget.check();
            if (inner!=null) {
                while (inner.hasNext()) {
                    var candidate=inner.next(); metrics.increment(JOIN_CANDIDATES);
                    if (compatible(row,candidate)) {
                        var values=new HashMap<>(row.values()); values.putAll(candidate.values());
                        var joined=new QueryRow(values);
                        if(condition.isPresent()&&!RdfExpressions.test(condition.get(),joined))continue;
                        matched=true;return joined;
                    }
                }
                inner.close(); inner=null;
                var unmatched=optional&&!matched ? row : null;
                releaseRow();
                if (unmatched!=null) return unmatched;
            }
            if (!outer.hasNext()) return null;
            row=outer.next(); bytes=memory.retain(row); matched=false;
            inner=right.apply(row);
        }
    }
    private static boolean compatible(QueryRow left,QueryRow right) {
        for (var entry:left.values().entrySet()) {
            var value=right.values().get(entry.getKey());
            if (value!=null&&!value.equals(entry.getValue())) return false;
        }
        return true;
    }
    private void releaseRow() { row=null; memory.release(bytes); bytes=0; }
    @Override protected void release() {
        try { if (inner!=null) inner.close(); }
        finally { try { if (outer!=null) outer.close(); }
            finally { inner=null; outer=null; releaseRow(); } }
    }
}
