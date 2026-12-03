package io.euphorya.engine;

import io.euphorya.algebra.*;
import io.euphorya.cypher.CypherFrontend;
import io.euphorya.model.*;
import io.euphorya.rdf.memory.MemoryRdfDataset;
import io.euphorya.source.*;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class CacheAdmissionTest {
    private static QueryBudget budget() { return new QueryBudget(1L << 20, 0, Instant.now().plusSeconds(30), () -> false); }
    private static QueryRequest request() { return QueryRequest.sparql("SELECT ?s WHERE {?s <urn:p> <urn:o>}", "urn:base:"); }
    private static MemoryRdfDataset dataset() { return new MemoryRdfDataset("default", List.of(Quad.triple(new Term.Iri("urn:s"), new Term.Iri("urn:p"), new Term.Iri("urn:o")))); }
    private static List<QueryRow> rows(PreparedSelect prepared) {
        try (var execution = prepared.execute(budget())) { var result = new ArrayList<QueryRow>(); execution.forEachRemaining(result::add); return result; }
    }

    @Test void oversizedPlansExecuteAndBypassBothCachesWithoutEvictingSmallQuery() {
        var limit = new PlanCachePolicy.Limit(128, 32_000, 8_000);
        var engine = new EuphoryaEngine(dataset(), null, new PlanCachePolicy(limit, limit, limit));
        var small = engine.prepare(request(), budget());
        assertSame(small, engine.prepare(request(), budget()));
        var largeRequest = QueryRequest.sparql(request().text() + " # " + "x".repeat(12_000), "urn:base:");
        var large = engine.prepare(largeRequest, budget());
        assertEquals(rows(small), rows(large)); assertNotSame(large, engine.prepare(largeRequest, budget()));
        assertSame(small, engine.prepare(request(), budget()));
        for (var kind : List.of(EuphoryaEngine.CacheKind.TEMPLATE, EuphoryaEngine.CacheKind.SPARQL)) {
            var stats = engine.cacheRetention().get(kind);
            assertEquals(1, stats.entries()); assertEquals(2, stats.bypasses()); assertEquals(0, stats.evictions());
            assertTrue(stats.estimatedBytes() <= stats.maxBytes());
        }
    }

    @Test void disabledCachesAndClearingKeepPreparedPlansExecutable() {
        var cached = new EuphoryaEngine(dataset()); var prepared = cached.prepare(request(), budget());
        assertTrue(cached.cacheRetention().get(EuphoryaEngine.CacheKind.SPARQL).estimatedBytes() > 0);
        cached.clearPlanCaches(); cached.cacheRetention().values().forEach(stats -> assertEquals(0, stats.estimatedBytes()));
        assertEquals(1, rows(prepared).size()); assertNotSame(prepared, cached.prepare(request(), budget()));
        var disabled = new EuphoryaEngine(dataset(), null, PlanCachePolicy.disabled());
        var first = disabled.prepare(request(), budget()); var second = disabled.prepare(request(), budget());
        assertNotSame(first, second); assertEquals(rows(first), rows(second));
        disabled.cacheRetention().values().forEach(stats -> assertEquals(0, stats.entries()));
    }

    @Test void physicalCypherReplanningUsesTheCachedTemplateWithoutCallingParserAgain() {
        var calls = new AtomicInteger(); var revision = new AtomicInteger();
        var frontend = new QueryFrontend() {
            final CypherFrontend delegate = new CypherFrontend();
            public QueryLanguage language() { return delegate.language(); }
            public ParsedQuery parse(QueryRequest query) { calls.incrementAndGet(); return delegate.parse(query); }
        };
        var graph = new PropertyGraphSource() {
            public String name() { return "g"; }
            public String version() { return "snapshot"; }
            public PlanningVersion planningVersion() { return new PlanningVersion(version(), revision.get(), List.of()); }
            public long estimateNodes(Set<String> labels) { return 1; }
            public CloseableIterator<Node> nodes(Set<String> labels, QueryBudget budget, QueryMetrics metrics) { throw new AssertionError("Preparation read rows"); }
            public Optional<Node> node(GraphValue.EntityId id, QueryBudget budget, QueryMetrics metrics) { throw new AssertionError("Preparation read rows"); }
            public CloseableIterator<Edge> edges(GraphValue.EntityId id, PropertyPattern.Direction direction, Set<String> types, QueryBudget budget, QueryMetrics metrics) { throw new AssertionError("Preparation read rows"); }
        };
        var engine = new EuphoryaEngine(List.of(frontend), null, graph, PlanCachePolicy.defaults());
        var query = QueryRequest.cypher("MATCH (n) RETURN n", "g");
        var first = engine.prepareCypher(query, budget()); revision.incrementAndGet();
        var second = engine.prepareCypher(query, budget()); assertNotSame(first, second);
        assertSame(second, engine.prepareCypher(query, budget())); assertEquals(1, calls.get());
        assertEquals(2, engine.cypherCacheStats().misses());
    }

    @Test void invalidRetentionPoliciesFailBeforeOpeningAnySources() {
        assertThrows(IllegalArgumentException.class, () -> new PlanCachePolicy.Limit(-1, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new PlanCachePolicy.Limit(1, 1, 2));
        assertThrows(IllegalArgumentException.class, () -> new PlanCachePolicy.Limit(1, -1, 0));
        assertThrows(NullPointerException.class, () -> new PlanCachePolicy(null, PlanCachePolicy.Limit.disabled(), PlanCachePolicy.Limit.disabled()));
    }
}
