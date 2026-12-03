package io.euphorya.engine;

import io.euphorya.algebra.*;
import io.euphorya.model.*;
import io.euphorya.rdf.memory.MemoryRdfDataset;
import io.euphorya.source.*;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import static org.junit.jupiter.api.Assertions.*;

class PreparationPressureTest {
    private static QueryBudget budget() { return new QueryBudget(1L << 20, 0, Instant.now().plusSeconds(30), () -> false); }

    @Test void bothLanguagesShareCapacityAndCachedQueriesExecuteWhilePhysicalPlanningIsBlocked() throws Exception {
        var started = new CountDownLatch(1); var release = new CountDownLatch(1);
        var planningThread = new AtomicReference<Thread>();
        var graph = new PropertyGraphSource() {
            public String name() { return "g"; }
            public String version() { return "immutable"; }
            public long estimateNodes(Set<String> labels) {
                if (labels.contains("Cold")) {
                    planningThread.set(Thread.currentThread()); started.countDown();
                    try { if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Timed out"); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
                }
                return 0;
            }
            public CloseableIterator<Node> nodes(Set<String> labels, QueryBudget budget, QueryMetrics metrics) {
                return new CloseableIterator<>() {
                    public boolean hasNext() { return false; }
                    public Node next() { throw new NoSuchElementException(); }
                    public void close() { }
                };
            }
            public Optional<Node> node(GraphValue.EntityId id, QueryBudget budget, QueryMetrics metrics) { return Optional.empty(); }
            public CloseableIterator<Edge> edges(GraphValue.EntityId id, PropertyPattern.Direction direction, Set<String> types, QueryBudget budget, QueryMetrics metrics) { throw new AssertionError("Unexpected edge scan"); }
        };
        var rdf = new MemoryRdfDataset("default", List.of(Quad.triple(new Term.Iri("urn:s"), new Term.Iri("urn:p"), new Term.Iri("urn:o"))));
        var engine = new EuphoryaEngine(rdf, graph, PlanCachePolicy.defaults(), new PreparationPolicy(1, 1));
        var sparql = QueryRequest.sparql("SELECT ?s WHERE {?s <urn:p> <urn:o>}", "urn:base:");
        var cypher = QueryRequest.cypher("MATCH (n) RETURN n", "g");
        engine.prepare(sparql, budget()); engine.prepareCypher(cypher, budget());
        try (var threads = Executors.newFixedThreadPool(2)) {
            var caller = new AtomicReference<Thread>();
            var owner = threads.submit(() -> {
                caller.set(Thread.currentThread());
                return engine.prepareCypher(QueryRequest.cypher("MATCH (n:Cold) RETURN n", "g"), budget());
            });
            Future<PreparedSelect> queued;
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS));
                queued = threads.submit(() -> engine.prepare(QueryRequest.sparql(sparql.text() + " # queued", "urn:base:"), budget()));
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (engine.preparationStats().waiting() != 1) {
                    if (System.nanoTime() >= deadline) fail("SPARQL did not enter the shared queue");
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
                }
                assertThrows(PreparationOverloadedException.class, () -> engine.prepareCypher(QueryRequest.cypher("MATCH (n:Overflow) RETURN n", "g"), budget()));
                try (var rows = engine.query(sparql, budget())) { assertTrue(rows.hasNext()); rows.next(); assertFalse(rows.hasNext()); }
                try (var rows = engine.query(cypher, budget())) { assertFalse(rows.hasNext()); }
                assertEquals(1, engine.preparationStats().active());
                assertEquals(caller.get(), planningThread.get(), "Planning must stay on the caller's thread");
            } finally { release.countDown(); }
            assertNotNull(owner.get(5, TimeUnit.SECONDS)); assertNotNull(queued.get(5, TimeUnit.SECONDS));
        }
        var stats = engine.preparationStats();
        assertEquals(0, stats.active()); assertEquals(0, stats.waiting());
        assertEquals(1, stats.peakActive()); assertEquals(1, stats.peakWaiting()); assertEquals(1, stats.rejected());
    }
}
