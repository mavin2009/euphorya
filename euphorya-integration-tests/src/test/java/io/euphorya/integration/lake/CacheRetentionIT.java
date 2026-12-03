package io.euphorya.integration.lake;

import io.euphorya.algebra.QueryRequest;
import io.euphorya.engine.EuphoryaEngine;
import io.euphorya.engine.PlanCachePolicy;
import io.euphorya.federation.AutoCatalog;
import io.euphorya.model.QueryRow;
import io.euphorya.source.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static io.euphorya.integration.lake.FederatedQueryIT.budget;
import static io.euphorya.source.QueryMetrics.Counter.*;
import static org.junit.jupiter.api.Assertions.*;

class CacheRetentionIT {
    @TempDir Path directory;
    private static final QueryRequest SPARQL = QueryRequest.sparql("SELECT ?name WHERE {?s <urn:cache:file/people/column/name> ?name}", "urn:cache:");
    private static final QueryRequest CYPHER = QueryRequest.cypher("MATCH (n:people) RETURN n.name AS name", "g");
    private static PlanCachePolicy policy() {
        var limit = new PlanCachePolicy.Limit(128, 16_384, 8_192);
        return new PlanCachePolicy(limit, limit, limit);
    }
    private AutoCatalog.Registration registration() throws Exception {
        var file = directory.resolve("people.csv"); Files.writeString(file, "id,name\n1,Ada\n2,Bob\n");
        var discovered = TableFiles.discover(file, 1L << 20, budget());
        return AutoCatalog.builder("urn:cache:", "g").add(new SourceSpec("file", SourceSpec.Kind.CSV, file.toUri(), Map.of()), "people", discovered.table()).build();
    }
    private static Map<QueryRow, Long> results(EuphoryaEngine engine, QueryRequest query) {
        try (var execution = engine.query(query, budget())) {
            var bag = new HashMap<QueryRow, Long>(); execution.forEachRemaining(row -> bag.merge(row, 1L, Long::sum));
            assertEquals(execution.metrics().count(CURSORS_OPENED), execution.metrics().count(CURSORS_CLOSED));
            assertEquals(0, execution.metrics().retainedBytes()); return bag;
        }
    }

    @Test void mixedLanguageChurnStaysInsideByteBoundsAndMatchesUncachedExecution() throws Exception {
        try (var session = registration().open(budget())) {
            var rdf = session.rdf("default", null); var graph = session.graph("g");
            var bounded = new EuphoryaEngine(rdf, graph, policy(), new io.euphorya.engine.PreparationPolicy(1, 0));
            var disabled = new EuphoryaEngine(rdf, graph, PlanCachePolicy.disabled());
            var expectedRdf = results(disabled, SPARQL); var expectedGraph = results(disabled, CYPHER);
            for (int i = 0; i < 200; i++) {
                assertEquals(expectedRdf, results(bounded, QueryRequest.sparql(SPARQL.text() + " # " + i, "urn:cache:")));
                assertEquals(expectedGraph, results(bounded, QueryRequest.cypher(CYPHER.text() + " // " + i, "g")));
                bounded.cacheRetention().values().forEach(stats -> {
                    assertTrue(stats.estimatedBytes() <= stats.maxBytes());
                    assertTrue(stats.peakEstimatedBytes() <= stats.maxBytes());
                });
            }
            assertEquals(1, bounded.preparationStats().peakActive());
            assertEquals(0, bounded.preparationStats().active());
            assertEquals(0, bounded.preparationStats().rejected());
            for (var entry : bounded.cacheRetention().entrySet()) {
                var stats = entry.getValue(); assertTrue(stats.evictions() > 0, entry.toString());
                assertTrue(stats.entries() < 128, "Byte bound should bind before entry count");
                System.out.printf("cache_churn kind=%s queries=400 bytes=%d peak=%d evictions=%d cap=%d%n",
                        entry.getKey(), stats.estimatedBytes(), stats.peakEstimatedBytes(), stats.evictions(), stats.maxBytes());
            }
            var prepared = bounded.prepareCypher(CYPHER, budget()); assertSame(prepared, bounded.prepareCypher(CYPHER, budget()));
            disabled.cacheRetention().values().forEach(stats -> assertEquals(0, stats.estimatedBytes()));
        }
    }

    @Test void oversizedQueriesExecuteWithoutRetainingSyntaxOrPhysicalPlans() throws Exception {
        try (var session = registration().open(budget())) {
            var engine = new EuphoryaEngine(session.rdf("default", null), session.graph("g"), policy());
            var rdf = QueryRequest.sparql(SPARQL.text() + " # " + "x".repeat(20_000), "urn:cache:");
            var graph = QueryRequest.cypher(CYPHER.text() + " // " + "x".repeat(20_000), "g");
            for (int i = 0; i < 3; i++) {
                assertEquals(2, results(engine, rdf).size()); assertEquals(2, results(engine, graph).size());
            }
            engine.cacheRetention().values().forEach(stats -> {
                assertEquals(0, stats.entries()); assertEquals(0, stats.estimatedBytes()); assertTrue(stats.bypasses() >= 3);
            });
        }
    }

    @Test void clearingCachesDoesNotCloseRunningQueriesOrCallerHeldPlans() throws Exception {
        try (var session = registration().open(budget())) {
            var engine = new EuphoryaEngine(session.rdf("default", null), session.graph("g"), policy());
            var prepared = engine.prepare(SPARQL, budget());
            try (var execution = prepared.execute(budget())) {
                execution.next(); engine.clearPlanCaches();
                engine.cacheRetention().values().forEach(stats -> assertEquals(0, stats.estimatedBytes()));
                assertTrue(execution.hasNext()); execution.next(); assertFalse(execution.hasNext());
                assertEquals(execution.metrics().count(CURSORS_OPENED), execution.metrics().count(CURSORS_CLOSED));
            }
            try (var execution = prepared.execute(budget())) {
                var rows = new ArrayList<QueryRow>(); execution.forEachRemaining(rows::add); assertEquals(2, rows.size());
            }
            assertNotSame(prepared, engine.prepare(SPARQL, budget()));
        }
    }
}
