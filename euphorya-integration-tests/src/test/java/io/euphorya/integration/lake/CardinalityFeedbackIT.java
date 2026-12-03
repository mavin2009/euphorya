package io.euphorya.integration.lake;

import io.euphorya.algebra.QueryRequest;
import io.euphorya.connectors.JdbcConnector;
import io.euphorya.engine.EuphoryaEngine;
import io.euphorya.federation.AutoCatalog;
import io.euphorya.federation.FederatedSession;
import io.euphorya.model.QueryRow;
import io.euphorya.runtime.QueryExecution;
import io.euphorya.source.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.euphorya.integration.lake.FederatedQueryIT.budget;
import static io.euphorya.source.QueryMetrics.Counter.*;
import static org.junit.jupiter.api.Assertions.*;

class CardinalityFeedbackIT {
    @TempDir Path directory;
    private static final String NS = "urn:feedback:";
    private static final FederatedSession.Table PEOPLE = new FederatedSession.Table("db", "PEOPLE");
    private static final QueryRequest NAMES = QueryRequest.sparql("SELECT ?name WHERE {?s <urn:feedback:db/PEOPLE/column/NAME> ?name}", NS);
    private static final QueryRequest JOIN = QueryRequest.cypher("MATCH (o:ORDERS)-[r:customer]->(p:PEOPLE) RETURN o.ID AS id, p.NAME AS name", "g");

    private static String database() throws Exception {
        String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        try (var connection = DriverManager.getConnection(url); var sql = connection.createStatement()) {
            sql.execute("CREATE TABLE PEOPLE (ID BIGINT PRIMARY KEY, NAME VARCHAR)");
            sql.execute("CREATE TABLE ORDERS (ID BIGINT PRIMARY KEY, PERSON_ID BIGINT)");
            sql.execute("CREATE TABLE EMPTY (ID BIGINT PRIMARY KEY)");
            sql.execute("INSERT INTO PEOPLE VALUES (1,'Ada'),(2,'Bob')");
            sql.execute("INSERT INTO ORDERS VALUES (1,1),(2,1),(3,1),(4,2),(5,2),(6,2)");
        }
        return url;
    }
    private static AutoCatalog.Registration registration(String url) {
        var jdbc = new JdbcConnector(); var spec = new SourceSpec("db", SourceSpec.Kind.JDBC, URI.create("urn:db"), Map.of());
        var people = jdbc.table(() -> DriverManager.getConnection(url), "PEOPLE", Map.of("ID", TableSource.Type.INTEGER, "NAME", TableSource.Type.TEXT));
        var orders = jdbc.table(() -> DriverManager.getConnection(url), "ORDERS", Map.of("ID", TableSource.Type.INTEGER, "PERSON_ID", TableSource.Type.INTEGER));
        var empty = jdbc.table(() -> DriverManager.getConnection(url), "EMPTY", Map.of("ID", TableSource.Type.INTEGER));
        return AutoCatalog.builder(NS, "g").add(spec, "PEOPLE", people, List.of("ID"), List.of())
                .add(spec, "ORDERS", orders, List.of("ID"), List.of(new TableSource.ForeignKey("customer", List.of("PERSON_ID"), "PEOPLE", List.of("ID"))))
                .add(spec, "EMPTY", empty, List.of("ID"), List.of()).build();
    }
    private static List<QueryRow> rows(QueryExecution execution) {
        try (execution) {
            var result = new ArrayList<QueryRow>(); execution.forEachRemaining(result::add);
            assertEquals(execution.metrics().count(CURSORS_OPENED), execution.metrics().count(CURSORS_CLOSED));
            assertEquals(0, execution.metrics().retainedBytes()); return result;
        }
    }
    private static Map<QueryRow, Long> bag(List<QueryRow> rows) {
        var result = new HashMap<QueryRow, Long>(); rows.forEach(row -> result.merge(row, 1L, Long::sum)); return result;
    }

    @Test void completedSqlScanCorrectsBothPlannersAndChangesCypherAnchor() throws Exception {
        try (var session = registration(database()).open(budget())) {
            var engine = new EuphoryaEngine(session.rdf("default", null), session.graph("g"));
            var coldSelect = engine.prepare(NAMES, budget()); var coldJoin = engine.prepareCypher(JOIN, budget());
            var emptyRequest = QueryRequest.cypher("MATCH (e:EMPTY) RETURN e", "g");
            var unrelated = engine.prepareCypher(emptyRequest, budget());
            assertEquals(10_000, coldSelect.plan().root().rows()); assertEquals("o", coldJoin.plan().anchor());
            assertTrue(session.cardinalities().get(PEOPLE).exactRows().isEmpty());
            var execution = coldSelect.execute(budget()); var names = rows(execution);
            assertEquals(2, names.size()); assertEquals(1, execution.metrics().count(SOURCE_CARDINALITY_PUBLICATIONS));
            assertEquals(OptionalLong.of(2), session.cardinalities().get(PEOPLE).exactRows());
            var warmSelect = engine.prepare(NAMES, budget()); var warmJoin = engine.prepareCypher(JOIN, budget());
            assertNotSame(coldSelect, warmSelect); assertEquals(2, warmSelect.plan().root().rows());
            assertNotSame(coldJoin, warmJoin); assertEquals("p", warmJoin.plan().anchor()); assertEquals(2, warmJoin.plan().estimatedAnchorRows());
            assertSame(unrelated, engine.prepareCypher(emptyRequest, budget()));
            assertEquals(bag(names), bag(rows(warmSelect.execute(budget()))));
            var before = rows(coldJoin.execute(budget())); var after = rows(warmJoin.execute(budget()));
            assertEquals(6, before.size()); assertEquals(bag(before), bag(after));
            var stable = engine.prepareCypher(JOIN, budget()); rows(stable.execute(budget()));
            assertSame(stable, engine.prepareCypher(JOIN, budget()));
            assertEquals(3, engine.templateCacheStats().misses());
            System.out.println("cardinality_feedback sql_rows=10000->2 cypher_anchor=o->p join_results=6 stable_reuse=true");
        }
    }

    @Test void partialFilteredAndCancelledSqlQueriesNeverClaimExactCardinality() throws Exception {
        try (var session = registration(database()).open(budget())) {
            var rdf = session.rdf("default", null); var engine = new EuphoryaEngine(rdf);
            var original = rdf.planningVersion();
            var filtered = QueryRequest.sparql("SELECT ?s WHERE {?s <urn:feedback:db/PEOPLE/column/NAME> \"Ada\"}", NS);
            assertEquals(1, rows(engine.query(filtered, budget())).size());
            assertTrue(rows(engine.query(QueryRequest.sparql(NAMES.text() + " LIMIT 0", NS), budget())).isEmpty());
            assertEquals(1, rows(engine.query(QueryRequest.sparql(NAMES.text() + " LIMIT 1", NS), budget())).size());
            var cancel = new AtomicBoolean(); var allowance = new QueryBudget(8L << 20, 0, Instant.now().plusSeconds(30), cancel::get);
            try (var execution = engine.query(NAMES, allowance)) {
                execution.next(); cancel.set(true); assertThrows(IllegalStateException.class, execution::hasNext);
                assertEquals(execution.metrics().count(CURSORS_OPENED), execution.metrics().count(CURSORS_CLOSED));
            }
            assertEquals(original, rdf.planningVersion());
            var info = session.cardinalities().get(PEOPLE);
            assertEquals(TableSource.CardinalityInfo.Confidence.UNKNOWN, info.confidence());
            assertEquals(0, info.completedScans()); assertEquals(2, info.discardedScans());
        }
    }

    @Test void zeroIsLearnedAndNewSessionsDoNotReusePriorCounts() throws Exception {
        var url = database(); var registration = registration(url);
        try (var session = registration.open(budget())) {
            var engine = new EuphoryaEngine(session.rdf("default", null), session.graph("g"));
            var empty = QueryRequest.cypher("MATCH (e:EMPTY) RETURN e", "g");
            var old = engine.prepareCypher(empty, budget()); assertTrue(rows(old.execute(budget())).isEmpty());
            var learned = engine.prepareCypher(empty, budget()); assertNotSame(old, learned); assertEquals(0, learned.plan().estimatedAnchorRows());
            rows(engine.query(NAMES, budget())); assertEquals(OptionalLong.of(2), session.cardinalities().get(PEOPLE).exactRows());
        }
        try (var connection = DriverManager.getConnection(url); var sql = connection.createStatement()) { sql.execute("INSERT INTO PEOPLE VALUES(3,'Cal')"); }
        try (var session = registration.open(budget())) {
            assertTrue(session.cardinalities().get(PEOPLE).exactRows().isEmpty());
            var engine = new EuphoryaEngine(session.rdf("default", null));
            assertEquals(3, rows(engine.query(NAMES, budget())).size());
            assertEquals(OptionalLong.of(3), session.cardinalities().get(PEOPLE).exactRows());
        }
    }

    @Test void accurateCsvDiscoveryGainsConfidenceWithoutReplanning() throws Exception {
        var path = directory.resolve("people.csv"); Files.writeString(path, "id,name\n1,Ada\n2,Bob\n");
        var discovered = TableFiles.discover(path, 1L << 20, budget());
        var registration = AutoCatalog.builder(NS, "g").add(new SourceSpec("file", SourceSpec.Kind.CSV, path.toUri(), Map.of()), "people", discovered.table()).build();
        try (var session = registration.open(budget())) {
            var engine = new EuphoryaEngine(session.rdf("default", null), session.graph("g"));
            var request = QueryRequest.cypher("MATCH (n:people) RETURN n", "g"); var prepared = engine.prepareCypher(request, budget());
            var execution = prepared.execute(budget()); assertEquals(2, rows(execution).size());
            assertEquals(1, execution.metrics().count(SOURCE_CARDINALITY_COMPLETIONS));
            assertEquals(0, execution.metrics().count(SOURCE_CARDINALITY_PUBLICATIONS));
            assertSame(prepared, engine.prepareCypher(request, budget()));
            assertEquals(TableSource.CardinalityInfo.Confidence.EXACT_SCAN, session.cardinalities().values().iterator().next().confidence());
        }
        assertEquals("id,name\n1,Ada\n2,Bob\n", Files.readString(path));
    }
}
