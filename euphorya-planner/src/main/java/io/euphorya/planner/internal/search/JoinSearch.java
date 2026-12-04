package io.euphorya.planner.internal.search;
import io.euphorya.planner.*;
import io.euphorya.planner.internal.cost.JoinEstimator;

import java.util.*;

/** Bounded bushy subset DP with a bounded multi-start, connected-first greedy fallback.
 * One winner per subset: interesting-order/property memoization remains future work.
 */
public final class JoinSearch {
    private final JoinEstimator costs = new JoinEstimator();
    public PhysicalPlan plan(List<Relation> relations, long memoryBytes) {
        return optimize(relations, PlannerOptions.defaults(memoryBytes)).plan();
    }
    public PlanningResult optimize(List<Relation> input, PlannerOptions options) {
        var relations = input.stream().sorted(Comparator.comparing(Relation::id)).toList();
        if (relations.stream().map(Relation::id).distinct().count() != relations.size())
            throw new IllegalArgumentException("Relation occurrence IDs must be unique");
        if (relations.isEmpty()) return new PlanningResult(new PhysicalPlan.Unit(), 0, false, "join identity");
        if (relations.size() > 256) throw new IllegalArgumentException("At most 256 relations per planning region");
        if (relations.size() > options.maxDpRelations())
            return new PlanningResult(greedy(relations, options), 0, true, "relation limit");
        int size = 1 << relations.size();
        var memo = new PhysicalPlan[size];
        for (int i = 0; i < relations.size(); i++) memo[1 << i] = scan(relations.get(i));
        long candidates = 0;
        for (int mask = 1; mask < size; mask++) {
            if (Integer.bitCount(mask) == 1) continue;
            for (int left = (mask - 1) & mask; left > 0; left = (left - 1) & mask) {
                int right = mask ^ left;
                if (right == 0) continue;
                // Do not manufacture Cartesian intermediates inside connected BGP regions.
                if (memo[left] == null || memo[right] == null || Collections.disjoint(memo[left].variables(), memo[right].variables())) continue;
                if (candidates >= options.maxCandidates())
                    return new PlanningResult(greedy(relations, options), candidates, true, "candidate limit");
                candidates++;
                var candidate = costs.choose(memo[left], memo[right], options);
                if (memo[mask] == null || candidate.cost() < memo[mask].cost()) memo[mask] = candidate;
            }
        }
        if (memo[size - 1] == null)
            return new PlanningResult(greedy(relations, options), candidates, true, "disconnected region");
        return new PlanningResult(memo[size - 1], candidates, false, "connected bushy subset search");
    }
    private PhysicalPlan scan(Relation relation) {
        var path = relation.paths().stream().min(Comparator.comparingDouble(Relation.AccessPath::cost)
                .thenComparing(Relation.AccessPath::id)).orElseThrow();
        return new PhysicalPlan.Scan(relation, path);
    }
    private PhysicalPlan greedy(List<Relation> relations, PlannerOptions options) {
        var remaining = new ArrayList<PhysicalPlan>(relations.stream().map(this::scan).toList());
        remaining.sort(Comparator.comparingDouble(PhysicalPlan::rows).thenComparingDouble(PhysicalPlan::cost));
        // A cheap reference scan can lead into an expensive unindexed lake edge, whereas a
        // slightly costlier selective source key can unlock lookups for the whole region.
        // Keep the original seed, then compare at most three alternatives. Extra exploration
        // shares a conservative candidate allowance; large regions/tiny budgets use one seed.
        long perSeed = Math.max(1L, (long)remaining.size() * (remaining.size()-1));
        int starts = (int)Math.min(Math.min(4,remaining.size()),1+options.maxCandidates()/perSeed);
        PhysicalPlan best = null;
        for(int seed=0;seed<starts;seed++){
            var candidate=greedyFrom(remaining,seed,options);
            if(best==null||candidate.cost()<best.cost())best=candidate;
        }
        return best;
    }
    private PhysicalPlan greedyFrom(List<PhysicalPlan> scans,int seed,PlannerOptions options){
        var remaining=new ArrayList<>(scans);
        PhysicalPlan result = remaining.remove(seed);
        while (!remaining.isEmpty()) {
            PhysicalPlan current = result;
            boolean connected = remaining.stream().anyMatch(p -> !Collections.disjoint(current.variables(), p.variables()));
            PhysicalPlan best = null; int selected = -1;
            for (int i = 0; i < remaining.size(); i++) {
                var next = remaining.get(i);
                if (connected && Collections.disjoint(result.variables(), next.variables())) continue;
                var candidate = costs.choose(result, next, options);
                var reverse = costs.choose(next, result, options);
                if (reverse.cost() < candidate.cost()) candidate = reverse;
                if (best == null || candidate.cost() < best.cost()) { best = candidate; selected = i; }
            }
            result = best; remaining.remove(selected);
        }
        return result;
    }
}
