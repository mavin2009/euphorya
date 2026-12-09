package io.euphorya.runtime;

import io.euphorya.planner.GraphPlan;
import io.euphorya.runtime.internal.graph.GraphOperators;
import io.euphorya.source.PropertyGraphSource;
import io.euphorya.source.QueryBudget;

/** Public execution entry point; mutable operator state belongs to each execution. */
public final class StreamingGraphExecutor {
    public PropertyGraphResult construct(GraphPlan plan, PropertyGraphSource source, QueryBudget budget) {
        return new GraphOperators().construct(plan, source, budget);
    }
    public QueryExecution execute(GraphPlan plan, PropertyGraphSource source, QueryBudget budget) {
        return new GraphOperators().execute(plan, source, budget);
    }
}
