package io.euphorya.planner;

public record PlanningResult(PhysicalPlan plan, long candidates, boolean usedFallback, String reason) {}
