package io.euphorya.engine;

import io.euphorya.runtime.*;
import io.euphorya.source.QueryBudget;

/** Graph-valued execution of a cached Cypher plan; it performs no writes. */
public record PreparedPropertyGraph(PreparedCypher solutions) {
    public PropertyGraphResult execute(QueryBudget budget) {
        return new StreamingGraphExecutor().construct(solutions.plan(), solutions.source(), budget);
    }
}
