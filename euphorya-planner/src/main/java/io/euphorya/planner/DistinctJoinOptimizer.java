package io.euphorya.planner;

import io.euphorya.planner.internal.rewrite.ExistenceRewrite;
import java.util.Set;

/** Public entry point for eligible DISTINCT-to-existence rewrites. */
public final class DistinctJoinOptimizer {
    private final ExistenceRewrite rewrite = new ExistenceRewrite();

    public PhysicalPlan optimize(PhysicalPlan plan, Set<String> projected, PlannerOptions options) {
        return rewrite.optimize(plan, projected, options);
    }
}
