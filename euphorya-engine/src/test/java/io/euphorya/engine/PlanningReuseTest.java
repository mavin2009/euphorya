package io.euphorya.engine;

import io.euphorya.algebra.PropertyPattern.Direction;
import io.euphorya.algebra.QueryRequest;
import io.euphorya.model.CloseableIterator;
import io.euphorya.model.GraphValue;
import io.euphorya.source.*;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class PlanningReuseTest {
    private static QueryBudget budget() {
        return new QueryBudget(1L << 20, 0, Instant.now().plusSeconds(30), () -> false);
    }
    private static QueryRequest request() {
        return QueryRequest.cypher("MATCH (n:Person) RETURN n", "g");
    }

    @Test void repeatedCypherPreparationSkipsMetadataPlanningAndNeverReadsRows() {
        var graph = new MetadataGraph(); var engine = new EuphoryaEngine(null, graph);
        var first = engine.prepareCypher(request(), budget());
        int coldCalls = graph.estimates;
        for (int i = 1; i < 100; i++) assertSame(first, engine.prepareCypher(request(), budget()));
        assertTrue(coldCalls > 0);
        assertEquals(coldCalls, graph.estimates);
        assertEquals(new EuphoryaEngine.CacheStats(1, 99, 1), engine.cypherCacheStats());
        assertEquals(0, engine.cacheStats().entries());
        System.out.printf("cypher_plan_reuse requests=100 compilations=1 metadata_estimates=%d%n", coldCalls);
    }

    @Test void capabilityRevisionAndSourceVersionInvalidateIndependently() {
        var graph = new MetadataGraph(); var engine = new EuphoryaEngine(null, graph);
        var first = engine.prepareCypher(request(), budget());
        graph.revision++;
        var revised = engine.prepareCypher(request(), budget());
        assertNotSame(first, revised);
        graph.snapshot = "next";
        assertNotSame(revised, engine.prepareCypher(request(), budget()));
        assertEquals(3, engine.cypherCacheStats().misses());
        assertEquals(new EuphoryaEngine.CacheStats(1, 2, 1), engine.templateCacheStats());
        assertThrows(IllegalArgumentException.class, () -> engine.prepareCypher(
                QueryRequest.cypher(request().text(), "another-graph"), budget()));
        assertEquals(3, engine.cypherCacheStats().entries());
    }

    @Test void planningMetadataMustRemainStableThroughCompilation() {
        var graph = new MetadataGraph(); var engine = new EuphoryaEngine(null, graph);
        graph.onEstimate = () -> graph.revision++;
        var failure = assertThrows(IllegalStateException.class, () -> engine.prepareCypher(request(), budget()));
        assertTrue(failure.getMessage().contains("changed during compilation"));
        assertEquals(0, engine.cypherCacheStats().entries());
        graph.onEstimate = () -> {};
        var successful = engine.prepareCypher(request(), budget());
        assertSame(successful, engine.prepareCypher(request(), budget()));
    }

    @Test void cancelledCompilationIsNotPublishedAndHotHitsRespectNewBudgets() {
        var graph = new MetadataGraph(); var engine = new EuphoryaEngine(null, graph);
        var cancelled = new AtomicBoolean();
        var cancellable = new QueryBudget(1024, 0, Instant.now().plusSeconds(30), cancelled::get);
        graph.onEstimate = () -> cancelled.set(true);
        assertThrows(IllegalStateException.class, () -> engine.prepareCypher(request(), cancellable));
        assertEquals(0, engine.cypherCacheStats().entries());
        graph.onEstimate = () -> {};
        var plan = engine.prepareCypher(request(), budget());
        assertThrows(IllegalStateException.class, () -> engine.prepareCypher(request(), cancellable));
        var expired = new QueryBudget(1024, 0, Instant.EPOCH, () -> false);
        assertThrows(IllegalStateException.class, () -> engine.prepareCypher(request(), expired));
        cancelled.set(false);
        assertSame(plan, engine.prepareCypher(request(), cancellable), "Cypher planning does not depend on execution memory");
    }

    @Test void cypherCacheHasLruEvictionAndKeepsRecentlyUsedEntries() {
        var engine = new EuphoryaEngine(null, new MetadataGraph());
        var oldest = engine.prepareCypher(request(), budget());
        var secondRequest = QueryRequest.cypher(request().text() + " // second", "g");
        var second = engine.prepareCypher(secondRequest, budget());
        for (int i = 0; i < 126; i++) engine.prepareCypher(QueryRequest.cypher(request().text() + " // " + i, "g"), budget());
        assertSame(oldest, engine.prepareCypher(request(), budget()));
        engine.prepareCypher(QueryRequest.cypher(request().text() + " // overflow", "g"), budget());
        assertSame(oldest, engine.prepareCypher(request(), budget()));
        assertNotSame(second, engine.prepareCypher(secondRequest, budget()));
        assertEquals(128, engine.cypherCacheStats().entries());
        assertEquals(128, engine.templateCacheStats().entries());
    }

    @Test void unsupportedQueriesNeverEnterTheCache() {
        var engine = new EuphoryaEngine(null, new MetadataGraph());
        var unsupported = QueryRequest.cypher("MATCH (n:Person) WHERE n.age > 5 RETURN n", "g");
        for (int i = 0; i < 2; i++) assertThrows(UnsupportedOperationException.class, () -> engine.prepareCypher(unsupported, budget()));
        assertEquals(new EuphoryaEngine.CacheStats(0, 0, 0), engine.cypherCacheStats());
        assertEquals(new EuphoryaEngine.CacheStats(0, 0, 2), engine.templateCacheStats());
    }

    @Test void compilerRejectionsReuseSyntaxButNeverPublishAPhysicalPlan() {
        var engine = new EuphoryaEngine(null, new MetadataGraph());
        var request = QueryRequest.cypher("MATCH (a)-[r]->(b)-[s]->(c) RETURN c", "g");
        for (int i = 0; i < 2; i++)
            assertThrows(UnsupportedOperationException.class, () -> engine.prepareCypher(request, budget()));
        assertEquals(new EuphoryaEngine.CacheStats(1, 1, 1), engine.templateCacheStats());
        assertEquals(new EuphoryaEngine.CacheStats(0, 0, 2), engine.cypherCacheStats());
    }

    private static final class MetadataGraph implements PropertyGraphSource {
        String snapshot = "fixed";
        long revision;
        int estimates;
        Runnable onEstimate = () -> {};
        public String name() { return "g"; }
        public String version() { return snapshot; }
        public PlanningVersion planningVersion() { return new PlanningVersion(snapshot, revision, List.of()); }
        public long estimateNodes(Set<String> labels) { estimates++; onEstimate.run(); return 1; }
        public CloseableIterator<Node> nodes(Set<String> labels, QueryBudget budget, QueryMetrics metrics) { throw new AssertionError("Planning read rows"); }
        public Optional<Node> node(GraphValue.EntityId id, QueryBudget budget, QueryMetrics metrics) { throw new AssertionError("Planning read rows"); }
        public CloseableIterator<Edge> edges(GraphValue.EntityId id, Direction direction, Set<String> types, QueryBudget budget, QueryMetrics metrics) { throw new AssertionError("Planning read rows"); }
    }
}
