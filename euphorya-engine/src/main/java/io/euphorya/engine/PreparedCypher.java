package io.euphorya.engine;
import io.euphorya.planner.GraphPlan;
import io.euphorya.source.*;
import io.euphorya.runtime.*;
/** Immutable source-scoped fragment; each execution owns fresh cursors. */
public record PreparedCypher(GraphPlan plan,PropertyGraphSource source) {
    public QueryExecution execute(QueryBudget budget){return new StreamingGraphExecutor().execute(plan,source,budget);}
}
