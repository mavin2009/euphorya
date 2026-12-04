package io.euphorya.engine.internal.compile;
import io.euphorya.engine.*;

import io.euphorya.algebra.LogicalPlan;
import io.euphorya.planner.*;
import io.euphorya.source.*;
import java.util.*;

/** Metadata-only planning of maximal BGP islands; never reorders across OPTIONAL.
 * Mutable state belongs to a single compile call, not the prepared-query cache.
 */
final class RdfRegionPlanner {
    private final RdfDataset dataset;
    private final PlannerOptions options;
    private final QueryBudget budget;
    private final Map<String,ScanSource> sources = new LinkedHashMap<>();
    private long candidates;
    private boolean fallback;
    private final List<String> reasons = new ArrayList<>();
    RdfRegionPlanner(RdfDataset dataset, PlannerOptions options, QueryBudget budget) {
        this.dataset=dataset; this.options=options; this.budget=budget;
    }
    Map<String,ScanSource> sources() { return sources; }
    PlanningResult plan(LogicalPlan region, Set<String> projected) {
        var patterns = new ArrayList<LogicalPlan.Match>();
        collect(region,patterns); // Validate the entire region and global pattern limit before source resolution.
        var plan = region(region, isBgp(region) ? projected : null);
        return new PlanningResult(plan,candidates,fallback,String.join("; ",reasons));
    }
    static boolean isBgp(LogicalPlan plan) {
        return switch (plan) {
            case LogicalPlan.Match ignored -> true;
            case LogicalPlan.Unit ignored -> true;
            case LogicalPlan.Join j -> isBgp(j.left()) && isBgp(j.right());
            default -> false;
        };
    }
    private PhysicalPlan region(LogicalPlan plan, Set<String> projected) {
        budget.check();
        if (isBgp(plan)) return bgp(plan,projected);
        return switch (plan) {
            case LogicalPlan.Minus m -> new PhysicalPlan.Minus(region(m.left(),null),region(m.right(),null));
            case LogicalPlan.Union u -> new PhysicalPlan.Union(region(u.left(),null),region(u.right(),null));
            case LogicalPlan.Values v -> new PhysicalPlan.Values(v.variables(),v.rows());
            case LogicalPlan.LeftJoin j -> join(region(j.left(),null),region(j.right(),null),true);
            case LogicalPlan.Join j -> join(region(j.left(),null),region(j.right(),null),false);
            default -> throw new UnsupportedOperationException("Unsupported RDF region: " + plan.getClass().getSimpleName());
        };
    }
    private PhysicalPlan join(PhysicalPlan left, PhysicalPlan right, boolean optional) {
        boolean indexed = false;
        double probeCost = right.cost(); double setupCost=0;
        if (options.indexedJoins() && right instanceof PhysicalPlan.Scan scan) {
            for (var path : scan.relation().paths()) {
                if (!path.lookupKeys().isEmpty() && left.definitelyBoundVariables().containsAll(path.lookupKeys())
                        && path.lookupSetupCost()+left.rows()*path.lookupCost() < setupCost+left.rows()*probeCost) {
                    right = new PhysicalPlan.Scan(scan.relation(),path);
                    probeCost = path.lookupCost(); setupCost=path.lookupSetupCost();indexed = true;
                }
            }
        }
        // Conservative upper bounds until conditional selectivity and null fractions are available.
        double rows = Math.min(1e100,left.rows() * (optional ? Math.max(1,right.rows()) : right.rows()));
        double cost = Math.min(1e100,left.cost() + setupCost + left.rows() * probeCost + rows);
        reasons.add((optional ? "OPTIONAL" : "nullable inner join") + " compatibility boundary");
        return new PhysicalPlan.CompatibilityJoin(left,right,optional,indexed,rows,cost);
    }
    private PhysicalPlan bgp(LogicalPlan plan, Set<String> projected) {
        var patterns = new ArrayList<LogicalPlan.Match>(); collect(plan,patterns);
        var scans = new ArrayList<ScanSource>();
        for (var pattern : patterns) { budget.check(); scans.add(dataset.source(pattern)); }
        if (projected != null) pruneOutputs(scans,projected);
        var relations = new ArrayList<Relation>();
        for (var source : scans) {
            budget.check();
            String id = "pattern-" + sources.size(); sources.put(id,source);
            var stats = source.statistics(); long width = 128L + 192L * source.variables().size();
            var paths = new ArrayList<Relation.AccessPath>();
            paths.add(new Relation.AccessPath("posting-scan",stats.estimatedRows(),stats.estimatedRows()+1d,width,stats.distinct()));
            for (String variable : new TreeSet<>(source.lookupVariables()))
                paths.add(new Relation.AccessPath("lookup:"+variable,stats.estimatedRows(),stats.estimatedRows()+2d,
                        width,stats.distinct(),Set.of(variable),source.lookupCost(variable),source.lookupSetupCost(variable),source.maxBatchSize(),source.batchLookupCost(variable)));
            relations.add(new Relation(id,source.variables(),paths));
        }
        var result = new CostPlanner().optimize(relations,options); budget.check();
        candidates += result.candidates(); fallback |= result.usedFallback(); reasons.add(result.reason());
        return result.plan();
    }
    private static void pruneOutputs(List<ScanSource> sources, Set<String> projected) {
        var occurrences = new HashMap<String,Integer>();
        for (var source : sources) for (String variable : source.variables()) occurrences.merge(variable,1,Integer::sum);
        for (int i=0;i<sources.size();i++) {
            var source=sources.get(i); var required=new HashSet<String>();
            for (String variable:source.variables()) if (projected.contains(variable)||occurrences.get(variable)>1) required.add(variable);
            sources.set(i,source.project(required));
        }
    }
    private static void collect(LogicalPlan plan,List<LogicalPlan.Match> result) {
        switch (plan) {
            case LogicalPlan.Match m -> {
                if (result.size()>=256) throw new IllegalArgumentException("RDF query exceeds 256 patterns");
                result.add(m);
            }
            case LogicalPlan.Join j -> { collect(j.left(),result); collect(j.right(),result); }
            case LogicalPlan.LeftJoin j -> { collect(j.left(),result); collect(j.right(),result); }
            case LogicalPlan.Minus m -> {collect(m.left(),result);collect(m.right(),result);}
            case LogicalPlan.Union u -> {collect(u.left(),result);collect(u.right(),result);}
            case LogicalPlan.Values ignored -> { }
            case LogicalPlan.Unit ignored -> { }
            default -> throw new UnsupportedOperationException("Unsupported RDF region: "+plan.getClass().getSimpleName());
        }
    }
}
