package io.euphorya.integration.graph;

import io.euphorya.algebra.QueryRequest;
import io.euphorya.engine.*;
import io.euphorya.graph.memory.MemoryPropertyGraph;
import io.euphorya.rdf.memory.MemoryRdfDataset;
import io.euphorya.model.*;
import io.euphorya.source.*;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import static io.euphorya.source.QueryMetrics.Counter.*;
import static org.junit.jupiter.api.Assertions.*;

class ConcurrentPreparationIT {
    private static QueryBudget budget() { return new QueryBudget(8L << 20, 0, Instant.now().plusSeconds(30), () -> false); }
    private static Map<QueryRow, Long> results(EuphoryaEngine engine, QueryRequest request) {
        var bag = new HashMap<QueryRow, Long>();
        try (var rows = engine.query(request, budget())) {
            rows.forEachRemaining(row -> bag.merge(row, 1L, Long::sum));
            assertEquals(rows.metrics().count(CURSORS_OPENED), rows.metrics().count(CURSORS_CLOSED));
            assertEquals(0, rows.metrics().retainedBytes());
        }
        return bag;
    }

    @Test void mixedNativeQueriesPreserveResultsUnderBoundedConcurrentPreparation() throws Exception {
        var quads = new ArrayList<Quad>(); var nodes = new ArrayList<PropertyGraphSource.Node>();
        for (int i = 0; i < 1000; i++) {
            quads.add(Quad.triple(new Term.Iri("urn:n:" + i), new Term.Iri("urn:p"), new Term.Iri("urn:o")));
            nodes.add(new PropertyGraphSource.Node(new GraphValue.EntityId("g", "n" + i), Set.of("Person"), Map.of()));
        }
        var rdf = new MemoryRdfDataset("default", quads); var graph = new MemoryPropertyGraph("g", nodes, List.of());
        var requests = List.of(QueryRequest.sparql("SELECT ?s WHERE {?s <urn:p> <urn:o>}", "urn:base:"),
                QueryRequest.cypher("MATCH (n:Person) RETURN n", "g"));
        var baseline = new EuphoryaEngine(rdf, graph);
        var expected = requests.stream().map(request -> results(baseline, request)).toList();
        for (var cachePolicy : List.of(PlanCachePolicy.defaults(), PlanCachePolicy.disabled())) {
            var engine = new EuphoryaEngine(rdf, graph, cachePolicy, new PreparationPolicy(2, 32));
            var ready = new CountDownLatch(16); var start = new CountDownLatch(1);
            try (var threads = Executors.newFixedThreadPool(16)) {
                var futures = new ArrayList<Future<Map<QueryRow, Long>>>();
                for (int i = 0; i < 64; i++) {
                    var request = requests.get(i % 2);
                    futures.add(threads.submit(() -> {
                        ready.countDown();
                        if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Start timed out");
                        return results(engine, request);
                    }));
                }
                try { assertTrue(ready.await(5, TimeUnit.SECONDS)); } finally { start.countDown(); }
                for (int i = 0; i < futures.size(); i++) assertEquals(expected.get(i % 2), futures.get(i).get(10, TimeUnit.SECONDS));
            }
            var stats = engine.preparationStats();
            assertEquals(0, stats.active()); assertEquals(0, stats.waiting()); assertEquals(0, stats.rejected());
            assertTrue(stats.peakActive() <= 2); assertTrue(stats.peakWaiting() <= 32);
            assertTrue(stats.admitted() >= 4);
            var work = engine.compilationStats();
            boolean cached = cachePolicy.templates().enabled();
            assertEquals(cached ? 2 : 64, work.get(EuphoryaEngine.CacheKind.TEMPLATE).started());
            assertEquals(cached ? 1 : 32, work.get(EuphoryaEngine.CacheKind.SPARQL).started());
            assertEquals(cached ? 1 : 32, work.get(EuphoryaEngine.CacheKind.CYPHER).started());
            System.out.printf("compilation_work cached=%s stages=%d reused_after_admission=%d%n", cached,
                    work.values().stream().mapToLong(EuphoryaEngine.CacheCompilation::started).sum(),
                    work.values().stream().mapToLong(EuphoryaEngine.CacheCompilation::reusedAfterAdmission).sum());
            System.out.printf("preparation_pressure queries=64 active_peak=%d waiting_peak=%d admissions=%d%n",
                    stats.peakActive(), stats.peakWaiting(), stats.admitted());
        }
    }
}
