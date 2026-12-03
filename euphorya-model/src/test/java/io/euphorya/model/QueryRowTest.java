package io.euphorya.model;

import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class QueryRowTest {
    @Test void nullUnboundAndRdfTermsRemainDistinct() {
        var row = new QueryRow(Map.of("null", GraphValue.Null.INSTANCE, "iri", new Term.Iri("urn:x")));
        assertTrue(row.get("unbound").isEmpty());
        assertEquals(GraphValue.Null.INSTANCE, row.get("null").orElseThrow());
        assertNotEquals(new GraphValue.Text("urn:x"), row.get("iri").orElseThrow());
        assertEquals(new Term.Iri("urn:x"), QueryRow.fromRdf(new Binding(Map.of("x", new Term.Iri("urn:x")))).get("x").orElseThrow());
    }
    @Test void graphAndEntityKindArePartOfIdentityAndParallelEdgesSurvive() {
        var id = new GraphValue.EntityId("g", "1");
        assertNotEquals(new GraphValue.Node(id), new GraphValue.Relationship(id));
        assertNotEquals(new GraphValue.Node(id), new GraphValue.Node(new GraphValue.EntityId("other", "1")));
        assertNotEquals(new GraphValue.Relationship(id), new GraphValue.Relationship(new GraphValue.EntityId("g", "2")));
    }
    @Test void pathShapeAndGraphScopeAreValidated() {
        var a = new GraphValue.Node(new GraphValue.EntityId("g", "a"));
        var edge = new GraphValue.Relationship(new GraphValue.EntityId("g", "r"));
        assertEquals(1, new GraphValue.Path(List.of(a), List.of()).nodes().size());
        assertThrows(IllegalArgumentException.class, () -> new GraphValue.Path(List.of(a), List.of(edge)));
        var b = new GraphValue.Node(new GraphValue.EntityId("other", "b"));
        assertThrows(IllegalArgumentException.class, () -> new GraphValue.Path(List.of(a,b), List.of(edge)));
    }
}
