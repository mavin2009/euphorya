package io.euphorya.sparql;

import io.euphorya.algebra.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SparqlFrontendTest {
    private final SparqlFrontend frontend = new SparqlFrontend();
    @Test void normalizesParserGeneratedSameTermWithoutEnablingGeneralFilters() {
        for(String query:java.util.List.of("SELECT ?s WHERE {?s <urn:p> ?s}","SELECT ?s WHERE {?s ?p ?s}")) {
            var project=assertInstanceOf(LogicalPlan.Project.class,frontend.parse(query,"urn:base:"));
            var pattern=assertInstanceOf(LogicalPlan.Match.class,project.input());
            assertEquals(pattern.subject(),pattern.object());
        }
        assertThrows(UnsupportedOperationException.class,()->frontend.parse("SELECT ?s WHERE {?s ?p ?o FILTER(sameTerm(?s,?o))}","urn:base:"));
    }
    @Test void lowersJoinProjectionDistinctAndSlice() {
        var result = frontend.parse("SELECT DISTINCT ?s WHERE { ?s <urn:p> ?o . ?s <urn:q> ?v } LIMIT 5 OFFSET 2", "urn:base:");
        var slice = assertInstanceOf(LogicalPlan.Slice.class, result);
        assertEquals(2, slice.offset()); assertEquals(5, slice.limit());
        var distinct = assertInstanceOf(LogicalPlan.Distinct.class, slice.input());
        var project = assertInstanceOf(LogicalPlan.Project.class, distinct.input());
        assertEquals(java.util.List.of("s"), project.variables());
        assertInstanceOf(LogicalPlan.Join.class, project.input());
    }
    @Test void preservesOptionalBoundaries() {
        var project=assertInstanceOf(LogicalPlan.Project.class,frontend.parse(
                "SELECT * WHERE {?s <urn:p> ?o OPTIONAL {?s <urn:q> ?x OPTIONAL {?x <urn:r> ?v}}}","urn:base:"));
        var optional=assertInstanceOf(LogicalPlan.LeftJoin.class,project.input());
        assertInstanceOf(LogicalPlan.Match.class,optional.left());
        assertInstanceOf(LogicalPlan.LeftJoin.class,optional.right());
    }
    @Test void malformedInputAndValidUpdatesHaveDistinctPublicFailures() {
        assertThrows(IllegalArgumentException.class, () -> frontend.parse("SELECT WHERE {", "urn:base:"));
        assertThrows(UnsupportedOperationException.class, () -> frontend.parse("INSERT DATA {<urn:s> <urn:p> <urn:o>}", "urn:base:"));
    }
    @Test void unsupportedSemanticsAreNeverSilentlyIgnored() {
        for (String query : java.util.List.of(
                "SELECT * WHERE { ?s <urn:p> ?o OPTIONAL { ?s <urn:q> ?x FILTER(?x = 1) } }",
                "SELECT * WHERE { ?s <urn:p> ?o FILTER(?o = 1) }",
                "SELECT * FROM <urn:g> WHERE { ?s ?p ?o }",
                "ASK { ?s ?p ?o }",
                "SELECT * WHERE { ?s <urn:p>* ?o }")) {
            assertThrows(UnsupportedOperationException.class, () -> frontend.parse(query, "urn:base:"), query);
        }
    }
}
