package io.euphorya.sparql;

import io.euphorya.model.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SparqlUpdatesTest {
    @Test void prefixesAndNamedGraphsLowerIntoOneAtomicChangeList() {
        var changes=SparqlUpdates.parse("PREFIX x: <urn:> INSERT DATA {GRAPH x:g {x:s x:p \"value\"}}; DELETE DATA {x:a x:p x:b}","urn:base:",1<<20,100,()->{});
        assertEquals(2,changes.size());
        assertEquals(RdfChange.Kind.ADD,changes.get(0).kind());
        assertEquals(new Term.Iri("urn:g"),changes.get(0).quads().getFirst().graph().orElseThrow());
        assertEquals(RdfChange.Kind.REMOVE,changes.get(1).kind());
    }
    @Test void unsupportedLaterOperationsCannotYieldPartialMutation() {
        assertThrows(UnsupportedOperationException.class,()->SparqlUpdates.parse("INSERT DATA {<urn:s> <urn:p> <urn:o>}; DELETE WHERE {?s ?p ?o}","urn:base:",1<<20,100,()->{}));
        assertThrows(IllegalArgumentException.class,()->SparqlUpdates.parse("DELETE DATA {_:b <urn:p> <urn:o>}","urn:base:",1<<20,100,()->{}));
        assertFalse(SparqlUpdates.isUpdate("SELECT * WHERE {?s ?p ?o}","urn:base:"));
        assertTrue(SparqlUpdates.isUpdate("INSERT DATA {}","urn:base:"));
    }
}
