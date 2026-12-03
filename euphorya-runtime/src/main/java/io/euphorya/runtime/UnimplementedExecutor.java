package io.euphorya.runtime;

import io.euphorya.model.QueryRow;
import io.euphorya.model.CloseableIterator;
import io.euphorya.planner.ExecutionPlan;
import io.euphorya.source.QueryBudget;

/** Explicit fallback for backend fragments with no executable implementation.
 * The engine uses StreamingRdfExecutor and StreamingGraphExecutor for supported fragments. */
public final class UnimplementedExecutor implements QueryExecutor {
    @Override public CloseableIterator<QueryRow> execute(ExecutionPlan plan, QueryBudget budget) {
        budget.check();
        throw new UnsupportedOperationException("No executor registered for this backend fragment");
    }
}
