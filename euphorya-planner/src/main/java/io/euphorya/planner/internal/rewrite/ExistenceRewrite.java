package io.euphorya.planner.internal.rewrite;
import io.euphorya.planner.*;

import java.util.*;

/** Root-only existence rewrite. Caller must prove projection followed immediately by DISTINCT,
 * with no intervening multiplicity-sensitive operator. This is not a bag-equivalent join rewrite.
 */
public final class ExistenceRewrite {
    public PhysicalPlan optimize(PhysicalPlan plan, Set<String> projected, PlannerOptions options) {
        if (!options.indexedJoins() || !options.distinctExistenceJoins()
                || !(plan instanceof PhysicalPlan.Join join) || join.algorithm() == PhysicalPlan.Algorithm.INDEX_SEMI_JOIN)
            return plan;
        PhysicalPlan best = candidate(join.left(), join.right(), join, projected, plan);
        return candidate(join.right(), join.left(), join, projected, best);
    }
    private PhysicalPlan candidate(PhysicalPlan outer, PhysicalPlan inner, PhysicalPlan.Join original,
                                   Set<String> projected, PhysicalPlan best) {
        if (!(inner instanceof PhysicalPlan.Scan scan) || !outer.variables().containsAll(projected)
                || Collections.disjoint(outer.variables(),inner.variables())) return best;
        for (var path : scan.relation().paths()) {
            if (path.lookupSetupCost()>0 || path.lookupKeys().isEmpty() || !outer.variables().containsAll(path.lookupKeys())) continue;
            double rows = Math.min(outer.rows(), original.rows());
            // Deliberately retain full lookup cost: no unsupported first-match selectivity assumption.
            double cost = Math.min(1e100, outer.cost() + path.lookupSetupCost() + outer.rows() * path.lookupCost() + rows);
            if (cost >= best.cost()) continue;
            var distinct = new HashMap<>(outer.distinct());
            distinct.replaceAll((key,value) -> Math.min(value,rows));
            best = new PhysicalPlan.Join(outer,new PhysicalPlan.Scan(scan.relation(),path),
                    PhysicalPlan.Algorithm.INDEX_SEMI_JOIN,rows,cost,distinct,
                    PhysicalPlan.BuildSide.NONE,outer.peakMemoryBytes());
        }
        return best;
    }
}
