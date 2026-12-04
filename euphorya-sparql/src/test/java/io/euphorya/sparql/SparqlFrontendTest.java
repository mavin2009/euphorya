package io.euphorya.sparql;

import io.euphorya.algebra.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SparqlFrontendTest {
    private final SparqlFrontend frontend = new SparqlFrontend();
    @Test void normalizesRepeatedVariablesAndPreservesExplicitFilters() {
        for(String query:java.util.List.of("SELECT ?s WHERE {?s <urn:p> ?s}","SELECT ?s WHERE {?s ?p ?s}")) {
            var project=assertInstanceOf(LogicalPlan.Project.class,frontend.parse(query,"urn:base:"));
            var pattern=assertInstanceOf(LogicalPlan.Match.class,project.input());
            assertEquals(pattern.subject(),pattern.object());
        }
        assertInstanceOf(LogicalPlan.Filter.class,assertInstanceOf(LogicalPlan.Project.class,frontend.parse("SELECT ?s WHERE {?s ?p ?o FILTER(sameTerm(?s,?o))}","urn:base:")).input());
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
    @Test void emptyFunctionSyntaxKeepsParserValidationAndQueryFormDetection(){
        assertTrue(SparqlFrontend.isAsk("PREFIX x:<urn:> ASK {BIND(CONCAT() AS ?x) FILTER(?x='')}","urn:base:"));
        assertFalse(SparqlFrontend.isAsk("SELECT (COALESCE() AS ?x) WHERE {}","urn:base:"));
        assertThrows(IllegalArgumentException.class,()->frontend.parse("SELECT (CONCAT() AS ?x) WHERE {?s unknown:p ?o}","urn:base:"));
        assertThrows(IllegalArgumentException.class,()->frontend.parse("SELECT (CONCAT() AS ?x) WHERE { BIND(1 AS ?x) }","urn:base:"));
        assertThrows(UnsupportedOperationException.class,()->frontend.parse("SELECT (CONCAT() AS ?x) FROM <urn:g> WHERE {}","urn:base:"));
    }
    @Test void malformedInputAndValidUpdatesHaveDistinctPublicFailures() {
        assertThrows(IllegalArgumentException.class, () -> frontend.parse("SELECT WHERE {", "urn:base:"));
        assertThrows(UnsupportedOperationException.class, () -> frontend.parse("INSERT DATA {<urn:s> <urn:p> <urn:o>}", "urn:base:"));
    }
    @Test void unsupportedSemanticsAreNeverSilentlyIgnored() {
        for (String query : java.util.List.of(
                "SELECT * WHERE { ?s <urn:p> ?o FILTER(<urn:unknown>(?o)) }",
                "SELECT * FROM <urn:g> WHERE { ?s ?p ?o }",
                "ASK { ?s ?p ?o }",
                "SELECT * WHERE { ?s <urn:p>* ?o }")) {
            assertThrows(UnsupportedOperationException.class, () -> frontend.parse(query, "urn:base:"), query);
        }
    }
}
