package io.euphorya.source;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Virtual property-graph mappings executed by the federation layer for typed table snapshots.
 * Keys are ordered, typed tuples; never ambiguous concatenated strings or RDF triples.
 * Property map entries map graph property names to source column names.
 */
public sealed interface PropertyGraphMapping extends VirtualGraphMapping {
    String graph();
    List<String> identityColumns();
    record Nodes(String id, String sourceId, String relation, String graph,
                 List<String> identityColumns, Set<String> labels,
                 Map<String, String> properties) implements PropertyGraphMapping {
        public Nodes {
            validate(id, sourceId, relation, graph, identityColumns);
            identityColumns = List.copyOf(identityColumns); labels = Set.copyOf(labels); properties = Map.copyOf(properties);
        }
    }
    record Endpoint(String nodeMappingId, List<String> keyColumns) {
        public Endpoint {
            Objects.requireNonNull(nodeMappingId); keyColumns = List.copyOf(keyColumns);
            if (keyColumns.isEmpty()) throw new IllegalArgumentException("Endpoint key required");
        }
    }
    record Relationships(String id, String sourceId, String relation, String graph,
                         List<String> identityColumns, String type, Endpoint start, Endpoint end,
                         Map<String, String> properties) implements PropertyGraphMapping {
        public Relationships {
            validate(id, sourceId, relation, graph, identityColumns);
            identityColumns = List.copyOf(identityColumns); properties = Map.copyOf(properties);
            if (type == null || type.isBlank()) throw new IllegalArgumentException("Relationship type required");
            Objects.requireNonNull(start); Objects.requireNonNull(end);
        }
    }
    private static void validate(String id, String source, String relation, String graph, List<String> keys) {
        for (String value : new String[]{id, source, relation, graph})
            if (value == null || value.isBlank()) throw new IllegalArgumentException("Mapping identifiers required");
        if (keys.isEmpty() || keys.stream().anyMatch(k -> k == null || k.isBlank()) || Set.copyOf(keys).size() != keys.size())
            throw new IllegalArgumentException("Distinct nonempty identity columns required");
    }
}
