package io.euphorya.engine;

import io.euphorya.planner.ExecutionPlan;
import io.euphorya.planner.PlanningResult;
import io.euphorya.runtime.*;
import io.euphorya.source.*;
import java.util.List;
import java.util.Map;

/** Immutable plan and pinned source handles. Each execution owns fresh cursors and metrics. */
public record PreparedSelect(ExecutionPlan plan, PlanningResult planning, Map<String,ScanSource> sources,
                             List<ResultStage> stages, String snapshotVersion) {
    public PreparedSelect { sources = Map.copyOf(sources); stages = List.copyOf(stages); }
    public QueryExecution execute(QueryBudget budget) {
        return new StreamingRdfExecutor(sources).execute(plan, budget, stages);
    }
}
