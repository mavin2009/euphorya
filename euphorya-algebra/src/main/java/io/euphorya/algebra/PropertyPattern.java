package io.euphorya.algebra;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** One MATCH scope. Keep every relationship occurrence for uniqueness enforcement;
 * do not lower it to independent RDF triple matches or deduplicate parallel edges.
 */
public record PropertyPattern(List<Node> nodes, List<Relationship> relationships, Uniqueness uniqueness) {
    public PropertyPattern {
        nodes = List.copyOf(nodes); relationships = List.copyOf(relationships);
        Objects.requireNonNull(uniqueness);
        if (nodes.isEmpty()) throw new IllegalArgumentException("Pattern needs a node");
        var names = nodes.stream().map(Node::variable).collect(java.util.stream.Collectors.toSet());
        for (var relationship : relationships)
            if (!names.contains(relationship.left()) || !names.contains(relationship.right()))
                throw new IllegalArgumentException("Relationship endpoint outside pattern");
    }
    public enum Direction { OUTGOING, INCOMING, UNDIRECTED }
    public enum Uniqueness { RELATIONSHIP_PER_MATCH }
    public record Node(String variable, Set<String> labels) {
        public Node { requireName(variable); labels = Set.copyOf(labels); }
    }
    public record Relationship(Optional<String> variable, String left, String right,
                               Set<String> types, Direction direction) {
        public Relationship {
            Objects.requireNonNull(variable); variable.ifPresent(PropertyPattern::requireName);
            requireName(left); requireName(right); types = Set.copyOf(types); Objects.requireNonNull(direction);
        }
    }
    private static void requireName(String name) {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("Variable name required");
    }
}
