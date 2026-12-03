package io.euphorya.planner;

import io.euphorya.planner.internal.search.JoinSearch;
import java.util.List;

/** Public entry point for bounded cost-based join planning. */
public final class CostPlanner {
    private final JoinSearch search = new JoinSearch();

    public PhysicalPlan plan(List<Relation> relations, long memoryBytes) {
        return search.plan(relations, memoryBytes);
    }

    public PlanningResult optimize(List<Relation> relations, PlannerOptions options) {
        return search.optimize(relations, options);
    }
}
