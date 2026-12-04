package io.euphorya.engine.internal.compile;
import io.euphorya.engine.*;

import io.euphorya.algebra.*;
import io.euphorya.planner.*;
import io.euphorya.source.RdfDataset;
import io.euphorya.runtime.ResultStage;
import io.euphorya.source.*;
import java.util.*;

/** Compile SELECT decorations over separately optimized RDF algebra regions.
 * OPTIONAL boundaries preserve solution compatibility and evaluation scope.
 */
public final class SelectCompiler {
    public PreparedSelect compile(ParsedQuery query, RdfDataset dataset, PlannerOptions options, QueryBudget budget) {
        if (query.language() != QueryLanguage.SPARQL_11) throw new UnsupportedOperationException("RDF SELECT compiler requires SPARQL");
        if (!query.graph().equals(dataset.name())) throw new IllegalArgumentException("Unknown RDF dataset: " + query.graph());
        var stages = new ArrayList<ResultStage>();
        LogicalPlan region = query.plan();
        while (true) {
            if (region instanceof LogicalPlan.Project p) { stages.add(new ResultStage.Project(p.variables())); region = p.input(); }
            else if (region instanceof LogicalPlan.Distinct d) { stages.add(new ResultStage.Distinct()); region = d.input(); }
            else if (region instanceof LogicalPlan.Slice s) { stages.add(new ResultStage.Slice(s.offset(),s.limit())); region = s.input(); }
            else break;
        }
        Collections.reverse(stages);
        Set<String> projected = options.projectionPushdown() && !stages.isEmpty()
                && stages.getFirst() instanceof ResultStage.Project p ? Set.copyOf(p.variables()) : null;
        var regions = new RdfRegionPlanner(dataset, options, budget);
        var planning = regions.plan(region, projected);
        // A projection preserves multiplicity; DISTINCT and other slices are top-k barriers.
        for(var stage:stages){
            if(stage instanceof ResultStage.Project)continue;
            if(stage instanceof ResultStage.Slice slice){
                var bounded=RdfRegionPlanner.limitOrder(planning.plan(),slice.offset(),slice.limit());
                planning=new PlanningResult(bounded,planning.candidates(),planning.usedFallback(),planning.reason());
            }
            break;
        }
        // Keep the projection and DISTINCT stages: the semi join only removes hidden RHS multiplicity.
        // A slice before DISTINCT (or any other shape) is a semantic barrier to this rewrite.
        if (RdfRegionPlanner.isBgp(region) && stages.size() >= 2 && stages.get(0) instanceof ResultStage.Project project
                && stages.get(1) instanceof ResultStage.Distinct
                && stages.subList(2,stages.size()).stream().allMatch(s -> s instanceof ResultStage.Slice)) {
            var optimized = new DistinctJoinOptimizer().optimize(planning.plan(),Set.copyOf(project.variables()),options);
            if (optimized != planning.plan()) planning = new PlanningResult(optimized,planning.candidates(),
                    planning.usedFallback(),planning.reason() + "; DISTINCT indexed existence rewrite");
        }
        return new PreparedSelect(new ExecutionPlan(query.language(), query.graph(), planning.plan()), planning,
                regions.sources(), stages, dataset.version());
    }
}
