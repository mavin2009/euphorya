package io.euphorya.integration.lake;

import io.euphorya.algebra.QueryRequest;
import io.euphorya.engine.EuphoryaEngine;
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

class QueryDependenciesIT {
    @TempDir Path directory;
    private static final String NS = "urn:dependencies:";
    private static QueryRequest select(String table) {
        return QueryRequest.sparql("SELECT ?s WHERE {?s <" + NS + "file/" + table
                + "/column/age> \"42\"^^<http://www.w3.org/2001/XMLSchema#long>}", NS);
    }
    private static QueryRequest graph(String table) {
        return QueryRequest.cypher("MATCH (n:" + table + ") RETURN n.age AS age", "g");
    }
    private AutoCatalog.Registration registration() throws Exception {
        var builder = AutoCatalog.builder(NS, "g");
        for (String table : List.of("alpha", "beta")) {
            var file = directory.resolve(table + ".csv"); var text = new StringBuilder("id,age\n");
            for (int i = 0; i < 100; i++) text.append(i).append(',').append(i).append('\n');
            Files.writeString(file, text);
            var discovered = TableFiles.discover(file, 1L << 20, budget());
            builder.add(new SourceSpec("file", SourceSpec.Kind.CSV, directory.toUri(), Map.of()), table, discovered.table());
        }
        return builder.build();
    }
    private static List<QueryRow> execute(EuphoryaEngine engine, QueryRequest request) {
        try (var execution = engine.query(request, budget())) {
            var result = new ArrayList<QueryRow>(); execution.forEachRemaining(result::add);
            assertEquals(0, execution.metrics().retainedBytes());
            assertEquals(execution.metrics().count(CURSORS_OPENED), execution.metrics().count(CURSORS_CLOSED));
            return result;
        }
    }

    @Test void unrelatedIndexPublicationPreservesBothLanguagePlansAndSyntax() throws Exception {
        try (var session = registration().open(budget())) {
            var engine = new EuphoryaEngine(session.rdf("default", null), session.graph("g"));
            var alpha = engine.prepare(select("alpha"), budget());
            var alphaGraph = engine.prepareCypher(graph("alpha"), budget());
            var beta = engine.prepare(select("beta"), budget());
            var betaGraph = engine.prepareCypher(graph("beta"), budget());
            assertTrue(session.indexes().values().stream().allMatch(index -> index.buildRows() == 0));
            assertEquals(1, execute(engine, select("beta")).size());
            assertSame(alpha, engine.prepare(select("alpha"), budget()));
            assertSame(alphaGraph, engine.prepareCypher(graph("alpha"), budget()));
            var betaWarm = engine.prepare(select("beta"), budget());
            assertNotSame(beta, betaWarm);
            assertNotSame(betaGraph, engine.prepareCypher(graph("beta"), budget()));
            assertEquals(4, engine.templateCacheStats().misses(), "Index changes must not cause re-parsing");
            assertEquals(100, execute(engine, graph("alpha")).size());
            assertEquals(1, execute(engine, select("alpha")).size());
            assertNotSame(alpha, engine.prepare(select("alpha"), budget()));
            assertNotSame(alphaGraph, engine.prepareCypher(graph("alpha"), budget()));
            assertSame(betaWarm, engine.prepare(select("beta"), budget()));
            System.out.println("query_dependencies beta_index=published alpha_rdf=reused alpha_cypher=reused beta_plans=refreshed");
        }
        try (var paths = Files.list(directory)) { assertEquals(2, paths.count()); }
    }

    @Test void optionalAndWildcardPatternsRetainAllPossibleDependencies() throws Exception {
        try (var session = registration().open(budget())) {
            var engine = new EuphoryaEngine(session.rdf("default", null), session.graph("g"));
            var optional = QueryRequest.sparql("SELECT ?s ?age ?other WHERE {?s <urn:dependencies:file/alpha/column/age> ?age OPTIONAL {?s <urn:dependencies:file/beta/column/age> ?other}}", NS);
            var wildcard = QueryRequest.sparql("SELECT ?s WHERE {?s ?p ?o}", NS);
            var nodes = QueryRequest.cypher("MATCH (n) RETURN n", "g");
            var beforeOptional = engine.prepare(optional, budget());
            var beforeWildcard = engine.prepare(wildcard, budget());
            var beforeNodes = engine.prepareCypher(nodes, budget());
            execute(engine, select("beta"));
            assertNotSame(beforeOptional, engine.prepare(optional, budget()));
            assertNotSame(beforeWildcard, engine.prepare(wildcard, budget()));
            assertNotSame(beforeNodes, engine.prepareCypher(nodes, budget()));
            var result = execute(engine, optional);
            assertEquals(100, result.size());
            assertTrue(result.stream().allMatch(row -> !row.values().containsKey("other")));
        }
    }

    @Test void queriesWithNoMappedDependenciesSurviveUnrelatedPublication() throws Exception {
        try (var session = registration().open(budget())) {
            var engine = new EuphoryaEngine(session.rdf("default", null), session.graph("g"));
            var absent = QueryRequest.sparql("SELECT ?s WHERE {?s <urn:absent> ?o}", NS);
            var unit = QueryRequest.sparql("SELECT ?x WHERE {}", NS);
            var noNodes = QueryRequest.cypher("MATCH (n:Missing) RETURN n", "g");
            var absentPlan = engine.prepare(absent, budget()); var unitPlan = engine.prepare(unit, budget());
            var noNodesPlan = engine.prepareCypher(noNodes, budget());
            execute(engine, select("alpha")); execute(engine, select("beta"));
            assertSame(absentPlan, engine.prepare(absent, budget())); assertSame(unitPlan, engine.prepare(unit, budget()));
            assertSame(noNodesPlan, engine.prepareCypher(noNodes, budget()));
            assertTrue(execute(engine, absent).isEmpty()); assertTrue(execute(engine, noNodes).isEmpty());
            assertEquals(List.of(new QueryRow(Map.of())), execute(engine, unit));
        }
    }
}
