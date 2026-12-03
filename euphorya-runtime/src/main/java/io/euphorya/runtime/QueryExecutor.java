package io.euphorya.runtime;

import io.euphorya.model.QueryRow;
import io.euphorya.model.CloseableIterator;
import io.euphorya.planner.ExecutionPlan;
import io.euphorya.source.QueryBudget;

/** Execution seam: operators must close children and release memory/spill reservations. */
public interface QueryExecutor {
    CloseableIterator<QueryRow> execute(ExecutionPlan plan, QueryBudget budget);
}
