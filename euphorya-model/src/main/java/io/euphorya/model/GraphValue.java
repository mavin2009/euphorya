package io.euphorya.model;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Initial property-graph value vocabulary. No implicit conversion to RDF terms.
 * Entity values are snapshot-resolved handles, not serialized property payloads.
 * Java record equality is structural; Cypher comparison belongs to its evaluator.
 */
public sealed interface GraphValue extends QueryValue {
    enum Null implements GraphValue { INSTANCE }
    record Text(String value) implements GraphValue { public Text { Objects.requireNonNull(value); } }
    record Integer(long value) implements GraphValue {}
    /** Exact base-ten scalar; lexical spelling is retained for RDF term identity and source round trips. */
    record Decimal(String lexical) implements GraphValue {
        public Decimal {
            Objects.requireNonNull(lexical);
            if(lexical.length()>4096||!lexical.matches("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)"))
                throw new IllegalArgumentException("Invalid or oversized decimal");
            new java.math.BigDecimal(lexical);
        }
        public java.math.BigDecimal value(){return new java.math.BigDecimal(lexical);}
    }
    record Floating(double value) implements GraphValue {}
    record Bool(boolean value) implements GraphValue {}
    record Sequence(List<GraphValue> values) implements GraphValue {
        public Sequence { values = List.copyOf(values); }
    }
    record Dictionary(Map<String, GraphValue> values) implements GraphValue {
        public Dictionary { values = Map.copyOf(values); }
    }
    /** Graph scope is part of identity; parallel relationships have different local IDs. */
    record EntityId(String graph, String local) {
        public EntityId {
            if (graph == null || graph.isBlank() || local == null || local.isBlank())
                throw new IllegalArgumentException("Graph and entity ID required");
        }
    }
    record Node(EntityId id) implements GraphValue { public Node { Objects.requireNonNull(id); } }
    record Relationship(EntityId id) implements GraphValue {
        public Relationship { Objects.requireNonNull(id); }
    }
    /** Alternating traversal handles; endpoint adjacency is checked against a source snapshot. */
    record Path(List<Node> nodes, List<Relationship> relationships) implements GraphValue {
        public Path {
            nodes = List.copyOf(nodes); relationships = List.copyOf(relationships);
            if (nodes.size() != relationships.size() + 1)
                throw new IllegalArgumentException("A path needs one more node than relationship");
            String graph = nodes.getFirst().id().graph();
            if (nodes.stream().anyMatch(n -> !n.id().graph().equals(graph)) ||
                    relationships.stream().anyMatch(r -> !r.id().graph().equals(graph)))
                throw new IllegalArgumentException("Path entities must belong to one graph");
        }
    }
}
