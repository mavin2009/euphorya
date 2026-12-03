package io.euphorya.model;
import org.junit.jupiter.api.Test;
import java.util.Map;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;

class BindingTest {
    @Test void mergeDistinguishesUnboundFromIncompatible() {
        var a = new Binding(Map.of("x", new Term.Iri("urn:a")));
        assertEquals(a, a.merge(new Binding(Map.of())).orElseThrow());
        assertTrue(a.merge(new Binding(Map.of("x", new Term.Iri("urn:b")))).isEmpty());
    }
    @Test void literalIdentityPreservesLexicalForm() {
        var integer = new Term.Iri("http://www.w3.org/2001/XMLSchema#integer");
        assertNotEquals(new Term.Literal("01", integer, Optional.empty()), new Term.Literal("1", integer, Optional.empty()));
    }
}
