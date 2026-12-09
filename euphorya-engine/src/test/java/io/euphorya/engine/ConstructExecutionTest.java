package io.euphorya.engine;

import io.euphorya.algebra.*;
import io.euphorya.model.*;
import io.euphorya.rdf.memory.MemoryRdfDataset;
import io.euphorya.source.*;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static io.euphorya.source.QueryMetrics.Counter.*;
import static org.junit.jupiter.api.Assertions.*;

class ConstructExecutionTest {
    static QueryBudget budget() { return new QueryBudget(8L << 20, 0, Instant.now().plusSeconds(30), () -> false); }
    static QueryRequest request(String q) { return QueryRequest.sparql(q, "urn:base:"); }
    static Term.Iri iri(String s) { return new Term.Iri("urn:" + s); }
    static EuphoryaEngine engine() { return new EuphoryaEngine(new MemoryRdfDataset("default", List.of(
            Quad.triple(iri("a"), iri("p"), iri("b")), Quad.triple(iri("b"), iri("p"), iri("c"))))); }
    static Set<Quad> graph(EuphoryaEngine engine, String query) {
        try (var result = engine.construct(request(query), budget())) {
            var triples = new HashSet<Quad>(); result.forEachRemaining(q -> assertTrue(triples.add(q), "Duplicate triple"));
            assertEquals(0, result.metrics().retainedBytes());
            assertEquals(result.metrics().count(CURSORS_OPENED), result.metrics().count(CURSORS_CLOSED));
            assertEquals(triples.size(), result.metrics().count(CONSTRUCTED_TRIPLES)); return triples;
        }
    }
    @Test void templatesPreserveBagSolutionsButProduceASet() {
        var engine = engine();
        assertEquals(Set.of(Quad.triple(iri("s"), iri("q"), iri("o"))), graph(engine,
                "CONSTRUCT {<urn:s> <urn:q> <urn:o> . <urn:s> <urn:q> <urn:o>} WHERE {?s ?p ?o}"));
        assertEquals(2, graph(engine, "CONSTRUCT WHERE {?s ?p ?o}").size());
        assertEquals(0, graph(engine, "CONSTRUCT { # empty\n } WHERE {?s ?p ?o}").size());
        assertEquals(0, graph(engine, "CONSTRUCT WHERE {}").size());
        assertEquals(1, graph(engine, "CONSTRUCT {<urn:s> <urn:p> <urn:o>} WHERE {}").size());
    }
    @Test void blankLabelsAreSharedWithinSolutionAndFreshBetweenSolutionsAndExecutions() {
        var prepared = engine().prepareConstruct(request("CONSTRUCT {_:b <urn:first> ?s; <urn:second> ?s} WHERE {?s ?p ?o}"), budget());
        var subjects = new HashSet<Term>();
        for (int run = 0; run < 2; run++) {
            try (var execution = prepared.execute(budget())) {
                var quads = new ArrayList<Quad>(); execution.forEachRemaining(quads::add); assertEquals(4, quads.size());
                var current = quads.stream().map(Quad::subject).collect(java.util.stream.Collectors.toSet());
                assertEquals(2, current.size()); for (var subject : current) assertTrue(subjects.add(subject));
            }
        }
    }
    @Test void omittedTriplesDoNotDiscardValidSiblingsAndModifiersPrecedeExpansion() {
        assertEquals(Set.of(Quad.triple(iri("s"), iri("ok"), iri("o"))), graph(engine(),
                "CONSTRUCT {?s ?p ?o . ?s <urn:missing> ?missing . ?s <urn:ok> ?o} WHERE {VALUES (?s ?p ?o) {(<urn:s> 42 <urn:o>)}}"));
        assertTrue(graph(engine(), "CONSTRUCT {?s <urn:p> <urn:o>} WHERE {VALUES ?s {42 UNDEF}} ").isEmpty());
        var rows = graph(engine(), "CONSTRUCT {?s <urn:q> ?o . ?s <urn:r> ?o} WHERE {?s <urn:p> ?o} ORDER BY ?s OFFSET 1 LIMIT 1");
        assertEquals(Set.of(Quad.triple(iri("b"), iri("q"), iri("c")), Quad.triple(iri("b"), iri("r"), iri("c"))), rows);
    }
    @Test void limitZeroAndEarlyCloseDoNotLeaveCursorsOrMemory() {
        try (var result = engine().construct(request("CONSTRUCT WHERE {?s ?p ?o} LIMIT 0"), budget())) {
            assertFalse(result.hasNext()); assertEquals(0, result.metrics().count(CURSORS_OPENED));
        }
        var result = engine().construct(request("CONSTRUCT WHERE {?s ?p ?o}"), budget());
        assertTrue(result.hasNext()); result.close(); result.close(); assertFalse(result.hasNext());
        assertEquals(0, result.metrics().retainedBytes());
        assertEquals(result.metrics().count(CURSORS_OPENED), result.metrics().count(CURSORS_CLOSED));
    }
    @Test void cancellationAndSharedMemoryBudgetCloseEveryCursor() {
        var prepared = engine().prepareConstruct(request("CONSTRUCT WHERE {?s ?p ?o}"), budget());
        var cancelled = new AtomicBoolean();
        var limits = new QueryBudget(8L << 20, 0, Instant.now().plusSeconds(30), cancelled::get);
        try (var execution = prepared.execute(limits)) {
            execution.next(); cancelled.set(true); assertThrows(IllegalStateException.class, execution::hasNext);
            assertEquals(0, execution.metrics().retainedBytes());
            assertEquals(execution.metrics().count(CURSORS_OPENED), execution.metrics().count(CURSORS_CLOSED));
        }
        try (var execution = prepared.execute(new QueryBudget(1, 0, Instant.now().plusSeconds(30), () -> false))) {
            assertThrows(IllegalStateException.class, execution::hasNext);
            assertEquals(0, execution.metrics().retainedBytes());
            assertEquals(execution.metrics().count(CURSORS_OPENED), execution.metrics().count(CURSORS_CLOSED));
        }
    }
    @Test void graphAndTableFormsCannotBeConfused() {
        assertThrows(UnsupportedOperationException.class, () -> engine().prepare(request("CONSTRUCT WHERE {?s ?p ?o}"), budget()));
        assertThrows(IllegalArgumentException.class, () -> engine().prepareConstruct(request("SELECT * WHERE {?s ?p ?o}"), budget()));
        assertThrows(IllegalArgumentException.class, () -> engine().prepareConstruct(request("DESCRIBE <urn:a>"), budget()));
        assertThrows(UnsupportedOperationException.class, () -> engine().prepareConstruct(request("CONSTRUCT WHERE {?s ?p ?o} GROUP BY ?s"), budget()));
    }
}
