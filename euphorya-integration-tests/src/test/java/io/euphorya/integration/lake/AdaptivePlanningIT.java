package io.euphorya.integration.lake;

import io.euphorya.algebra.QueryRequest;
import io.euphorya.engine.EuphoryaEngine;
import io.euphorya.engine.PreparedSelect;
import io.euphorya.federation.AutoCatalog;
import io.euphorya.model.*;
import io.euphorya.planner.Explain;
import io.euphorya.rdf.memory.MemoryRdfDataset;
import io.euphorya.source.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static io.euphorya.integration.lake.FederatedQueryIT.budget;
import static io.euphorya.source.QueryMetrics.Counter.*;
import static org.junit.jupiter.api.Assertions.*;

/** Exercises feedback from actual source index transitions through both language caches. */
class AdaptivePlanningIT {
    @TempDir Path directory;
    private static final String NS = "urn:adaptive:";
    private static final QueryRequest AGE = QueryRequest.sparql(
            "SELECT ?s WHERE {?s <urn:adaptive:file/people/column/age> \"42\"^^<http://www.w3.org/2001/XMLSchema#long>}", NS);
    private static final QueryRequest NODES = QueryRequest.cypher("MATCH (n:people) RETURN n.age AS age", "g");

    private AutoCatalog.Registration registration(long indexBytes) throws Exception {
        var path = directory.resolve("people.csv"); var rows = new StringBuilder("id,age\n");
        for (int i = 0; i < 1000; i++) rows.append(i).append(',').append(i % 100).append('\n');
        Files.writeString(path, rows);
        var discovered = TableFiles.discover(path, indexBytes, budget());
        return AutoCatalog.builder(NS, "g").add(new SourceSpec("file", discovered.kind(), path.toUri(), Map.of()),
                "people", discovered.table()).build();
    }
    private static List<QueryRow> rows(PreparedSelect prepared) {
        try (var execution = prepared.execute(budget())) {
            var result = new ArrayList<QueryRow>(); execution.forEachRemaining(result::add);
            assertEquals(0, execution.metrics().retainedBytes());
            assertEquals(execution.metrics().count(CURSORS_OPENED), execution.metrics().count(CURSORS_CLOSED));
            return result;
        }
    }

    @Test void publishedIndexInvalidatesBothLanguagePlansButPreservesSnapshotIdentity() throws Exception {
        try (var session = registration(2L << 20).open(budget())) {
            var rdf = session.rdf("default", null); var graph = session.graph("g");
            var engine = new EuphoryaEngine(rdf, graph);
            String snapshot = rdf.version(); var original = rdf.planningVersion();
            var select = engine.prepare(AGE, budget()); var cypher = engine.prepareCypher(NODES, budget());
            assertSame(select, engine.prepare(AGE, budget()));
            assertSame(cypher, engine.prepareCypher(NODES, budget()));
            assertTrue(session.indexes().values().stream().allMatch(index -> index.buildRows() == 0));
            var cold = rows(select);
            assertEquals(10, cold.size()); assertEquals(snapshot, rdf.version());
            assertNotEquals(original, rdf.planningVersion());
            var warm = engine.prepare(AGE, budget()); var warmGraph = engine.prepareCypher(NODES, budget());
            assertNotSame(select, warm); assertNotSame(cypher, warmGraph);
            assertEquals(cold, rows(warm));
            assertSame(warm, engine.prepare(AGE, budget()));
            assertSame(warmGraph, engine.prepareCypher(NODES, budget()));
            assertEquals(2, engine.cacheStats().misses()); assertEquals(2, engine.cypherCacheStats().misses());
        }
    }

    @Test void warmPlanDropsPaidIndexBuildCostAndRetainedColdPlanStillExecutesCorrectly() throws Exception {
        var registration = registration(2L << 20); var nativeRows = new ArrayList<Quad>();
        for (int i = 0; i < 10; i++) nativeRows.add(Quad.triple(
                AutoCatalog.rowIri(NS, "file", "people", List.of(new GraphValue.Text("" + i))),
                new Term.Iri("urn:chosen"), new Term.Iri("urn:yes")));
        try (var session = registration.open(budget())) {
            var engine = new EuphoryaEngine(session.rdf("default", new MemoryRdfDataset("default", nativeRows)));
            var query = QueryRequest.sparql("SELECT ?s ?age WHERE {?s <urn:chosen> <urn:yes> . ?s <urn:adaptive:file/people/column/age> ?age}", NS);
            var cold = engine.prepare(query, budget()); String before = Explain.text(cold.plan().root());
            assertTrue(before.contains("lookupSetup=1000.0"), before);
            var expected = rows(cold); var warm = engine.prepare(query, budget());
            String after = Explain.text(warm.plan().root());
            assertNotSame(cold, warm); assertFalse(after.contains("lookupSetup=1000.0"), after);
            assertEquals(new HashSet<>(expected), new HashSet<>(rows(warm)));
            assertEquals(new HashSet<>(expected), new HashSet<>(rows(cold)));
            assertEquals(10, expected.size());
            System.out.printf("adaptive_plan cold_setup=1000 warm_setup=0 cache_misses=%d%n", engine.cacheStats().misses());
        }
    }

    @Test void replannedDistinctQueriesPreserveProjectionAndDuplicateSemantics() throws Exception {
        var registration = registration(2L << 20); var nativeRows = new ArrayList<Quad>();
        for (int i = 0; i < 10; i++) nativeRows.add(Quad.triple(new Term.Iri("urn:selection:" + i),
                new Term.Iri("urn:chosen"), new Term.Literal("" + i,
                        new Term.Iri("http://www.w3.org/2001/XMLSchema#long"), Optional.empty())));
        try (var session = registration.open(budget())) {
            var engine = new EuphoryaEngine(session.rdf("default", new MemoryRdfDataset("default", nativeRows)));
            var query = QueryRequest.sparql("SELECT DISTINCT ?age WHERE {?s <urn:chosen> ?age . ?row <urn:adaptive:file/people/column/age> ?age}", NS);
            var cold = engine.prepare(query, budget());
            assertFalse(Explain.text(cold.plan().root()).contains("INDEX_SEMI_JOIN"));
            // Another query learns the age index, feeding back into the previously cached DISTINCT join.
            rows(engine.prepare(AGE, budget()));
            var expected = rows(cold);
            var warm = engine.prepare(query, budget());
            var explain = Explain.text(warm.plan().root());
            assertNotSame(cold, warm);
            assertFalse(explain.contains("lookupSetup=1000.0"), explain);
            assertTrue(warm.plan().root().cost() < cold.plan().root().cost(), explain);
            assertEquals(new HashSet<>(expected), new HashSet<>(rows(warm)));
            assertEquals(10, expected.size());
        }
    }

    @Test void partialAndCancelledBuildsDoNotInvalidatePlans() throws Exception {
        try (var session = registration(2L << 20).open(budget())) {
            var rdf = session.rdf("default", null); var engine = new EuphoryaEngine(rdf);
            var version = rdf.planningVersion(); var prepared = engine.prepare(AGE, budget());
            try (var execution = prepared.execute(budget())) { execution.next(); }
            assertEquals(version, rdf.planningVersion()); assertSame(prepared, engine.prepare(AGE, budget()));
            var cancelled = new java.util.concurrent.atomic.AtomicBoolean();
            var allowance = new QueryBudget(8L << 20, 0, java.time.Instant.now().plusSeconds(30), cancelled::get);
            try (var execution = prepared.execute(allowance)) {
                execution.next(); cancelled.set(true);
                assertThrows(IllegalStateException.class, execution::hasNext);
                assertEquals(0, execution.metrics().retainedBytes());
                assertEquals(execution.metrics().count(CURSORS_OPENED), execution.metrics().count(CURSORS_CLOSED));
            }
            assertEquals(version, rdf.planningVersion()); assertSame(prepared, engine.prepare(AGE, budget()));
            assertTrue(session.indexes().values().stream().allMatch(index -> index.distinctValues().isEmpty()));
        }
    }

    @Test void budgetFallbackChangesPlanningVersionOnceAndStableScansReuseIt() throws Exception {
        try (var session = registration(256).open(budget())) {
            var rdf = session.rdf("default", null); var engine = new EuphoryaEngine(rdf);
            var original = rdf.planningVersion(); var cold = engine.prepare(AGE, budget());
            var expected = rows(cold); var fallback = rdf.planningVersion();
            assertNotEquals(original, fallback);
            var next = engine.prepare(AGE, budget()); assertNotSame(cold, next);
            assertEquals(expected, rows(next)); assertEquals(fallback, rdf.planningVersion());
            assertSame(next, engine.prepare(AGE, budget()));
            assertEquals(2, engine.cacheStats().misses());
            assertTrue(session.indexes().values().stream().allMatch(index -> index.state() == TableSource.IndexInfo.State.BUDGET_FALLBACK));
        }
    }
}
