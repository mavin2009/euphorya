package io.euphorya.runtime;

import io.euphorya.planner.ExecutionPlan;
import io.euphorya.runtime.internal.rdf.RdfOperators;
import io.euphorya.source.QueryBudget;
import io.euphorya.source.ScanSource;
import java.util.List;
import java.util.Map;

/** Public execution entry point; mutable operator state belongs to each execution. */
public final class StreamingRdfExecutor implements QueryExecutor {
    private final RdfOperators operators;

    public StreamingRdfExecutor(Map<String, ScanSource> sources) {
        operators = new RdfOperators(sources);
    }

    @Override public QueryExecution execute(ExecutionPlan plan, QueryBudget budget) {
        return operators.execute(plan, budget);
    }

    public QueryExecution execute(ExecutionPlan plan, QueryBudget budget, List<ResultStage> stages) {
        return operators.execute(plan, budget, stages);
    }
}
