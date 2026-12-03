package io.euphorya.planner.internal.cost;
import io.euphorya.planner.*;

import java.util.*;

/** Cost units are relative work, not milliseconds. Statistics may over/underestimate.
 * Unknown/correlated multi-key selectivity uses the strongest single NDV reduction,
 * avoiding the old independence assumption that multiplied every reduction.
 */
public final class JoinEstimator {
    public PhysicalPlan.Join choose(PhysicalPlan left, PhysicalPlan right, PlannerOptions options) {
        var shared = new HashSet<>(left.variables()); shared.retainAll(right.variables());
        double reduction = 1;
        for (String variable : shared) {
            Double l = left.distinct().get(variable), r = right.distinct().get(variable);
            if (l != null && r != null) reduction = Math.max(reduction, Math.max(l, r));
        }
        double rows = cap(left.rows() * right.rows() / reduction);
        var ndv = new HashMap<>(left.distinct());
        right.distinct().forEach((v,n) -> ndv.merge(v, n, Math::min));
        ndv.replaceAll((v,n) -> Math.min(n, rows));
        double nested = cap(left.cost() + left.rows() * (right.cost() + right.rows()) + rows);
        var best = new PhysicalPlan.Join(left, right, PhysicalPlan.Algorithm.NESTED_LOOP,
                rows, nested, ndv, PhysicalPlan.BuildSide.NONE, left.peakMemoryBytes() + right.peakMemoryBytes());
        if (!shared.isEmpty()) {
            double leftBytes = retained(left), rightBytes = retained(right);
            var side = leftBytes <= rightBytes ? PhysicalPlan.BuildSide.LEFT : PhysicalPlan.BuildSide.RIGHT;
            // Both children can have active operators while the table is retained.
            double peak = Math.min(leftBytes, rightBytes) + left.peakMemoryBytes() + right.peakMemoryBytes();
            double cost = cap(left.cost() + right.cost() + left.rows() + right.rows() + rows);
            if (peak <= options.memoryBytes() && cost <= best.cost())
                best = new PhysicalPlan.Join(left, right, PhysicalPlan.Algorithm.HASH, rows, cost, ndv, side, peak);
        }
        // Consider lookup alternatives even when their full scan is more expensive.
        if (options.indexedJoins() && right instanceof PhysicalPlan.Scan scan) {
            for (var path : scan.relation().paths()) {
                if (path.lookupKeys().isEmpty() || !left.variables().containsAll(path.lookupKeys())) continue;
                double cost = cap(left.cost() + path.lookupSetupCost() + left.rows() * path.lookupCost() + rows);
                if (cost < best.cost()) best = new PhysicalPlan.Join(left, new PhysicalPlan.Scan(scan.relation(), path),
                        PhysicalPlan.Algorithm.INDEX_NESTED_LOOP, rows, cost, ndv, PhysicalPlan.BuildSide.NONE, left.peakMemoryBytes());
                double batchBytes = Math.min(left.rows(),path.batchSize()) * (4d*left.rowBytes()+1024d);
                double batchCost = cap(left.cost()+path.lookupSetupCost()+Math.ceil(left.rows()/path.batchSize())*path.batchLookupCost()+rows);
                if (options.batchedJoins() && path.batchSize()>1 && left.rows()>1
                        && batchBytes<=Math.min(1L<<20,options.memoryBytes()/8)
                        && batchBytes+left.peakMemoryBytes()<=options.memoryBytes() && batchCost<best.cost())
                    best = new PhysicalPlan.Join(left,new PhysicalPlan.Scan(scan.relation(),path),
                            PhysicalPlan.Algorithm.BATCHED_INDEX_NESTED_LOOP,rows,batchCost,ndv,
                            PhysicalPlan.BuildSide.NONE,batchBytes+left.peakMemoryBytes());
                // Reuse is keyed by ALL shared variables, not merely the chosen index key.
                double keys = 1;
                for (String variable : shared) keys = Math.min(left.rows(), keys * left.distinct().getOrDefault(variable, left.rows()));
                double fanout = rows / Math.max(1, left.rows());
                double retained = keys * ((fanout + 1) * (right.rowBytes() + 128d));
                double memoCost = cap(left.cost() + path.lookupSetupCost() + keys * path.lookupCost() + rows + left.rows() * 0.1);
                if (options.memoizedJoins() && keys <= 128 && fanout <= 256 && keys < left.rows() * 0.75
                        && retained <= Math.min(1L << 20, options.memoryBytes() / 8)
                        && retained + left.peakMemoryBytes() <= options.memoryBytes() && memoCost < best.cost())
                    best = new PhysicalPlan.Join(left, new PhysicalPlan.Scan(scan.relation(), path),
                            PhysicalPlan.Algorithm.MEMOIZED_INDEX_NESTED_LOOP, rows, memoCost, ndv,
                            PhysicalPlan.BuildSide.NONE, retained + left.peakMemoryBytes());
            }
        }
        return best;
    }
    private static double retained(PhysicalPlan plan) { return cap(plan.rows() * (plan.rowBytes() + 128d)); }
    private static double cap(double value) { return Math.min(value, 1e100); }
}
