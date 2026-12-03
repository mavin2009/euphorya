package io.euphorya.planner;

import io.euphorya.algebra.ParsedQuery;
import io.euphorya.planner.internal.graph.GraphPlanning;
import io.euphorya.source.PropertyGraphSource;

/** Public entry point for property graph seed and traversal planning. */
public final class GraphPlanner {
    private final GraphPlanning planning = new GraphPlanning();

    public GraphPlan plan(ParsedQuery query, PropertyGraphSource source) {
        return planning.plan(query, source);
    }
}
