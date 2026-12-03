package io.euphorya.source;
import io.euphorya.algebra.PropertyPattern.Direction;
import io.euphorya.model.*;
import java.util.*;
/** Snapshot-scoped node/adjacency access. Graph handles retain identity independently of properties. */
public interface PropertyGraphSource {
    record Node(GraphValue.EntityId id, Set<String> labels, Map<String,GraphValue> properties) {
        public Node { Objects.requireNonNull(id); labels=Set.copyOf(labels);properties=Map.copyOf(properties); }
    }
    record Edge(GraphValue.EntityId id, GraphValue.EntityId start, GraphValue.EntityId end,
                String type, Map<String,GraphValue> properties) {
        public Edge {
            Objects.requireNonNull(id); Objects.requireNonNull(start); Objects.requireNonNull(end);
            if(type==null||type.isBlank()||!id.graph().equals(start.graph())||!id.graph().equals(end.graph()))
                throw new IllegalArgumentException("Invalid edge type or graph scope");
            properties=Map.copyOf(properties);
        }
    }
    String name();
    String version();
    /** Metadata-only plan identity; override when access capabilities or estimates change. */
    default PlanningVersion planningVersion() { return PlanningVersion.snapshot(version()); }
    /** Track seed, relationship and endpoint sources for all possible planning orientations.
     * Implementations may narrow dependencies using metadata only; the default tracks the whole view.
     */
    default PlanningVersion planningVersion(List<io.euphorya.algebra.PropertyPattern> patterns) { return planningVersion(); }
    long estimateNodes(Set<String> labels);
    CloseableIterator<Node> nodes(Set<String> labels, QueryBudget budget, QueryMetrics metrics);
    Optional<Node> node(GraphValue.EntityId id, QueryBudget budget, QueryMetrics metrics);
    CloseableIterator<Edge> edges(GraphValue.EntityId node, Direction direction, Set<String> types,
                                  QueryBudget budget, QueryMetrics metrics);
}
