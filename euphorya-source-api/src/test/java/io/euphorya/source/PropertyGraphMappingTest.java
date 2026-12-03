package io.euphorya.source;

import org.junit.jupiter.api.Test;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

class PropertyGraphMappingTest {
    private final SourceSpec source = new SourceSpec("data", SourceSpec.Kind.CSV, URI.create("file:///data.csv"), Map.of());
    private PropertyGraphMapping.Nodes nodes(String graph) {
        return new PropertyGraphMapping.Nodes("people", "data", "people", graph, List.of("person_id"), Set.of("Person"), Map.of("name", "name"));
    }
    private PropertyGraphMapping.Relationships edges(String target) {
        return new PropertyGraphMapping.Relationships("knows", "data", "knows", "g", List.of("relationship_id"), "KNOWS",
                new PropertyGraphMapping.Endpoint(target, List.of("from_id")),
                new PropertyGraphMapping.Endpoint(target, List.of("to_id")), Map.of());
    }
    @Test void acceptsExplicitRelationshipKeysAndEndpoints() {
        var catalog = new Catalog(1, Map.of("data", source), List.of(nodes("g"), edges("people")));
        assertEquals(2, catalog.mappings().size());
    }
    @Test void rejectsDanglingAndCrossGraphEndpointMappingsAndDuplicateIds() {
        assertThrows(IllegalArgumentException.class, () -> new Catalog(1, Map.of("data", source), List.of(nodes("g"), edges("missing"))));
        assertThrows(IllegalArgumentException.class, () -> new Catalog(1, Map.of("data", source), List.of(nodes("other"), edges("people"))));
        assertThrows(IllegalArgumentException.class, () -> new Catalog(1, Map.of("data", source), List.of(nodes("g"), nodes("g"))));
    }
}
