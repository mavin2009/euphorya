package io.euphorya.source;

import java.util.List;
import java.util.Map;

/** Immutable version used in plan-cache keys and EXPLAIN provenance. */
public record Catalog(long version, Map<String, SourceSpec> sources, List<VirtualGraphMapping> mappings) {
    public Catalog {
        sources = Map.copyOf(sources); mappings = List.copyOf(mappings);
        if(version<0)throw new IllegalArgumentException("Nonnegative catalog version required");
        for(var entry:sources.entrySet())if(!entry.getKey().equals(entry.getValue().id()))throw new IllegalArgumentException("Source registry key/ID mismatch");
        for (var mapping : mappings)
            if (!sources.containsKey(mapping.sourceId())) throw new IllegalArgumentException("Unknown mapping source: " + mapping.sourceId());
        var byId = new java.util.HashMap<String, VirtualGraphMapping>();
        for (var mapping : mappings)
            if (byId.putIfAbsent(mapping.id(), mapping) != null) throw new IllegalArgumentException("Duplicate mapping: " + mapping.id());
        for (var mapping : mappings) if (mapping instanceof PropertyGraphMapping.Relationships rel) {
            for (var endpoint : List.of(rel.start(), rel.end())) {
                if (!(byId.get(endpoint.nodeMappingId()) instanceof PropertyGraphMapping.Nodes nodes)
                        || !nodes.graph().equals(rel.graph()) || nodes.identityColumns().size() != endpoint.keyColumns().size())
                    throw new IllegalArgumentException("Endpoint must reference node keys in the same graph: " + endpoint.nodeMappingId());
            }
        }
    }
}
