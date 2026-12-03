package io.euphorya.planner;

import io.euphorya.planner.internal.cost.JoinEstimator;

/** Public entry point for physical join strategy costing. */
public final class JoinCostModel {
    private final JoinEstimator estimator = new JoinEstimator();

    public PhysicalPlan.Join choose(PhysicalPlan left, PhysicalPlan right, PlannerOptions options) {
        return estimator.choose(left, right, options);
    }
}
