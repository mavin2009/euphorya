package io.euphorya.planner;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** All paths must cover the SAME complete logical relation, never alternate shards.
 * Variables in this initial inner-join planner are always bound.
 */
public record Relation(String id, Set<String> variables, List<AccessPath> paths) {
    public Relation {
        variables = Set.copyOf(variables); paths = List.copyOf(paths);
        if (id == null || id.isBlank() || paths.isEmpty()) throw new IllegalArgumentException("Relation and paths required");
        for (var path : paths) if (!variables.containsAll(path.distinct().keySet()))
            throw new IllegalArgumentException("Distinct estimates name unknown variables");
        if (paths.stream().map(AccessPath::id).distinct().count() != paths.size())
            throw new IllegalArgumentException("Duplicate access path ID");
        for (var path : paths) if (!variables.containsAll(path.lookupKeys()))
            throw new IllegalArgumentException("Lookup keys name unknown variables");
    }
    public record AccessPath(String id, double rows, double cost, long rowBytes, Map<String, Double> distinct,
                             Set<String> lookupKeys, double lookupCost, double lookupSetupCost, int batchSize, double batchLookupCost) {
        public AccessPath(String id,double rows,double cost,long rowBytes,Map<String,Double> distinct,
                          Set<String> lookupKeys,double lookupCost,double lookupSetupCost) {
            this(id,rows,cost,rowBytes,distinct,lookupKeys,lookupCost,lookupSetupCost,1,lookupCost);
        }
        public AccessPath(String id,double rows,double cost,long rowBytes,Map<String,Double> distinct,
                          Set<String> lookupKeys,double lookupCost) {
            this(id,rows,cost,rowBytes,distinct,lookupKeys,lookupCost,0);
        }
        public AccessPath(String id, double rows, double cost, long rowBytes, Map<String, Double> distinct) {
            this(id, rows, cost, rowBytes, distinct, Set.of(), 0);
        }
        public AccessPath {
            if (id == null || id.isBlank() || !Double.isFinite(rows) || !Double.isFinite(cost) || rows < 0 || cost < 0 || rowBytes <= 0)
                throw new IllegalArgumentException("Invalid access-path estimates");
            if (batchSize < 1 || batchSize > 64 || !Double.isFinite(batchLookupCost) || batchLookupCost < 0)
                throw new IllegalArgumentException("Invalid batch lookup estimate");
            distinct = Map.copyOf(distinct);
            lookupKeys = Set.copyOf(lookupKeys);
            if (!Double.isFinite(lookupCost) || lookupCost < 0 || !Double.isFinite(lookupSetupCost) || lookupSetupCost < 0) throw new IllegalArgumentException("Invalid lookup cost");
            for (double n : distinct.values()) if (!Double.isFinite(n) || n < 0 || n > rows)
                throw new IllegalArgumentException("Invalid distinct count");
        }
    }
}
