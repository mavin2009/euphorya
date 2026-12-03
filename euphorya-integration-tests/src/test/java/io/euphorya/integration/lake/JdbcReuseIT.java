package io.euphorya.integration.lake;

import io.euphorya.algebra.QueryRequest;
import io.euphorya.connectors.JdbcConnector;
import io.euphorya.engine.EuphoryaEngine;
import io.euphorya.federation.AutoCatalog;
import io.euphorya.model.GraphValue;
import io.euphorya.model.QueryRow;
import io.euphorya.source.QueryBudget;
import io.euphorya.source.QueryMetrics;
import io.euphorya.source.SourceSpec;
import io.euphorya.source.TableSource;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.euphorya.source.QueryMetrics.Counter.*;
import static org.junit.jupiter.api.Assertions.*;

/** Public-API regression and work-count evidence; no timing thresholds or driver plan-cache assumptions. */
class JdbcReuseIT {
    private static final Map<String, TableSource.Type> SCHEMA = Map.of(
            "ID", TableSource.Type.INTEGER, "NAME", TableSource.Type.TEXT);

    private static QueryBudget budget() {
        return new QueryBudget(8L << 20, 0, Instant.now().plusSeconds(30), () -> false);
    }

    private static String database() throws SQLException {
        String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        try (var connection = DriverManager.getConnection(url); var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE PEOPLE (ID BIGINT PRIMARY KEY, NAME VARCHAR)");
            statement.execute("INSERT INTO PEOPLE VALUES (1,'Ada'), (2,'Bob'), (3,NULL)");
        }
        return url;
    }

    private static TableSource source(Probe probe, int capacity, boolean reuse) {
        return new JdbcConnector().table(probe::open, "PEOPLE", SCHEMA,
                new JdbcConnector.Options(64, capacity, reuse));
    }

    private static List<Map<String, GraphValue>> scan(TableSource.Snapshot snapshot, Set<String> columns,
                                                     Map<String, GraphValue> bindings, QueryMetrics metrics) {
        try (var cursor = snapshot.scan(columns, bindings, budget(), metrics)) {
            var result = new ArrayList<Map<String, GraphValue>>();
            cursor.forEachRemaining(result::add);
            return result;
        }
    }

    @Test void bothLanguagesReuseStatementsAndKeepExactResultBags() throws Exception {
        String url = database();
        for (boolean sparql : List.of(true, false)) {
            List<List<QueryRow>> baseline = null;
            for (boolean reuse : List.of(false, true)) {
                var probe = new Probe(url);
                var registration = AutoCatalog.builder("urn:lake:", "g").add(
                        new SourceSpec("db", SourceSpec.Kind.JDBC, URI.create("urn:db"), Map.of()),
                        "PEOPLE", source(probe, 8, reuse), List.of("ID"), List.of()).build();
                long prepares = 0, hits = 0;
                var actual = new ArrayList<List<QueryRow>>();
                try (var session = registration.open(budget())) {
                    var engine = new EuphoryaEngine(session.rdf("default", null), session.graph("g"));
                    for (int i = 0; i < 100; i++) {
                        long id = i % 2 + 1;
                        var subject = AutoCatalog.rowIri("urn:lake:", "db", "PEOPLE", List.of(new GraphValue.Integer(id)));
                        var query = sparql
                                ? QueryRequest.sparql("SELECT ?name WHERE {<" + subject.value()
                                        + "> <urn:lake:db/PEOPLE/column/NAME> ?name}", "urn:lake:")
                                : QueryRequest.cypher("MATCH (n:PEOPLE) RETURN n.ID AS id, n.NAME AS name", "g");
                        try (var execution = engine.query(query, budget())) {
                            var rows = new ArrayList<QueryRow>();
                            execution.forEachRemaining(rows::add);
                            assertEquals(sparql ? 1 : 3, rows.size());
                            actual.add(rows);
                            prepares += execution.metrics().count(SQL_PREPARES);
                            hits += execution.metrics().count(SQL_STATEMENT_REUSES);
                            assertEquals(execution.metrics().count(CURSORS_OPENED), execution.metrics().count(CURSORS_CLOSED));
                            assertEquals(0, execution.metrics().retainedBytes());
                        }
                    }
                    var planning = sparql ? engine.cacheStats() : engine.cypherCacheStats();
                    assertEquals(2, planning.misses());
                    assertEquals(98, planning.hits());
                }
                if (baseline == null) baseline = actual; else assertEquals(baseline, actual);
                if (sparql) assertNotEquals(actual.get(0), actual.get(1), "Reused parameters must change results");
                assertEquals(reuse ? 1 : 100, prepares);
                assertEquals(reuse ? 99 : 0, hits);
                assertEquals(prepares, probe.prepares);
                probe.assertClosed();
                System.out.printf("jdbc_reuse language=%s enabled=%s queries=100 prepares=%d reuse_hits=%d%n",
                        sparql ? "sparql" : "cypher", reuse, prepares, hits);
            }
        }
    }

    @Test void activeCursorsNeverShareAStatementAndCapacityFailureLeavesThemUsable() throws Exception {
        var probe = new Probe(database());
        var metrics = new QueryMetrics();
        try (var snapshot = source(probe, 2, true).open(budget());
             var first = snapshot.scan(Set.of("NAME"), Map.of("ID", new GraphValue.Integer(1)), budget(), metrics);
             var second = snapshot.scan(Set.of("NAME"), Map.of("ID", new GraphValue.Integer(2)), budget(), metrics)) {
            assertTrue(first.hasNext()); assertTrue(second.hasNext());
            try (var excess = snapshot.scan(Set.of("ID"), Map.of(), budget(), metrics)) {
                assertThrows(IllegalStateException.class, excess::hasNext);
            }
            assertEquals(new GraphValue.Text("Ada"), first.next().get("NAME"));
            assertEquals(new GraphValue.Text("Bob"), second.next().get("NAME"));
            assertEquals(2, probe.prepares);
        }
        probe.assertClosed();
        assertEquals(metrics.count(CURSORS_OPENED), metrics.count(CURSORS_CLOSED));
    }

    @Test void idleStatementsAreEvictedAndNullBindingsHaveSeparateSqlShapes() throws Exception {
        var probe = new Probe(database());
        var metrics = new QueryMetrics();
        try (var snapshot = source(probe, 1, true).open(budget())) {
            assertEquals(1, scan(snapshot, Set.of("ID"), Map.of("NAME", new GraphValue.Text("Ada")), metrics).size());
            assertEquals(List.of(Map.of("ID", new GraphValue.Integer(3))),
                    scan(snapshot, Set.of("ID"), Map.of("NAME", GraphValue.Null.INSTANCE), metrics));
            assertEquals(List.of(Map.of("ID", new GraphValue.Integer(2))),
                    scan(snapshot, Set.of("ID"), Map.of("NAME", new GraphValue.Text("Bob")), metrics));
            assertEquals(3, metrics.count(SQL_PREPARES));
            assertEquals(2, metrics.count(SQL_STATEMENT_EVICTIONS));
            assertEquals(2, probe.statementCloses);
        }
        probe.assertClosed();
    }

    @Test void failedExecutionDiscardsLeaseAndNextQueryRecovers() throws Exception {
        var probe = new Probe(database());
        var metrics = new QueryMetrics();
        try (var snapshot = source(probe, 1, true).open(budget())) {
            probe.failExecute = true;
            assertThrows(IllegalStateException.class, () -> scan(snapshot, Set.of("NAME"), Map.of(), metrics));
            assertEquals(1, probe.statementCloses);
            assertEquals(3, scan(snapshot, Set.of("NAME"), Map.of(), metrics).size());
            assertEquals(2, probe.prepares);
        }
        probe.assertClosed();
    }

    @Test void resultCloseFailureDiscardsLeaseAndSnapshotStillCloses() throws Exception {
        var probe = new Probe(database());
        var metrics = new QueryMetrics();
        try (var snapshot = source(probe, 1, true).open(budget())) {
            var cursor = snapshot.scan(Set.of("NAME"), Map.of(), budget(), metrics);
            assertTrue(cursor.hasNext()); probe.failResultClose = true;
            assertThrows(IllegalStateException.class, cursor::close);
            assertEquals(1, probe.statementCloses);
            assertEquals(3, scan(snapshot, Set.of("NAME"), Map.of(), metrics).size());
        }
        probe.assertClosed();
    }

    @Test void earlyCloseAndCancellationReleaseResultsAndResetEveryLease() throws Exception {
        var probe = new Probe(database());
        var metrics = new QueryMetrics();
        var cancelled = new AtomicBoolean();
        try (var snapshot = source(probe, 1, true).open(budget())) {
            try (var cursor = snapshot.scan(Set.of("NAME"), Map.of(), budget(), metrics)) { cursor.next(); }
            var shortBudget = new QueryBudget(8L << 20, 0, Instant.now().plusSeconds(2), cancelled::get);
            try (var cursor = snapshot.scan(Set.of("NAME"), Map.of(), shortBudget, metrics)) {
                cursor.next(); cancelled.set(true);
                assertThrows(IllegalStateException.class, cursor::hasNext);
            }
            assertEquals(3, scan(snapshot, Set.of("NAME"), Map.of(), metrics).size());
            assertEquals(1, probe.prepares);
            assertEquals(List.of(64, 64, 64), probe.fetchSizes);
            assertEquals(3, probe.parameterClears);
            assertEquals(3, probe.timeouts.size());
            assertTrue(probe.timeouts.get(0) > probe.timeouts.get(1));
            assertTrue(probe.timeouts.get(2) > probe.timeouts.get(1));
        }
        probe.assertClosed();
    }

    @Test void newSnapshotsObserveCommittedChangesAndNeverReuseOldResults() throws Exception {
        String url = database(); var probe = new Probe(url); var source = source(probe, 1, true);
        var metrics = new QueryMetrics();
        try (var snapshot = source.open(budget())) {
            assertEquals(new GraphValue.Text("Ada"), scan(snapshot, Set.of("NAME"), Map.of("ID", new GraphValue.Integer(1)), metrics).getFirst().get("NAME"));
        }
        try (var connection = DriverManager.getConnection(url); var statement = connection.createStatement()) {
            statement.execute("UPDATE PEOPLE SET NAME='Grace' WHERE ID=1");
        }
        try (var snapshot = source.open(budget())) {
            assertEquals(new GraphValue.Text("Grace"), scan(snapshot, Set.of("NAME"), Map.of("ID", new GraphValue.Integer(1)), metrics).getFirst().get("NAME"));
        }
        assertEquals(2, probe.prepares); probe.assertClosed();
    }

    @Test void configurationRejectsUnboundedOrInvalidLimits() {
        assertThrows(IllegalArgumentException.class, () -> new JdbcConnector.Options(0, 1, true));
        assertThrows(IllegalArgumentException.class, () -> new JdbcConnector.Options(1, 0, true));
        assertThrows(IllegalArgumentException.class, () -> new JdbcConnector.Options(100_001, 1, true));
        assertThrows(IllegalArgumentException.class, () -> new JdbcConnector.Options(1, 1025, true));
    }

    /** Wraps a real H2 driver to independently count physical resources and inject recoverable failures. */
    private static final class Probe {
        final String url;
        int prepares, statementCloses, results, resultCloses, connections, connectionCloses, parameterClears;
        boolean failExecute, failResultClose;
        final List<Integer> fetchSizes = new ArrayList<>(), timeouts = new ArrayList<>();
        Probe(String url) { this.url = url; }
        Connection open() throws SQLException {
            connections++;
            return wrap(Connection.class, DriverManager.getConnection(url));
        }
        <T> T wrap(Class<T> type, T delegate) {
            return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> {
                String name = method.getName();
                if (type == PreparedStatement.class) {
                    if (name.equals("executeQuery") && failExecute) { failExecute = false; throw new SQLException("Injected execution failure"); }
                    if (name.equals("clearParameters")) parameterClears++;
                    if (name.equals("setFetchSize")) fetchSizes.add((Integer) args[0]);
                    if (name.equals("setQueryTimeout")) timeouts.add((Integer) args[0]);
                }
                Object result;
                try { result = method.invoke(delegate, args); }
                catch (InvocationTargetException failure) { throw failure.getCause(); }
                if (name.equals("prepareStatement")) { prepares++; return wrap(PreparedStatement.class, (PreparedStatement) result); }
                if (name.equals("executeQuery") && result instanceof ResultSet rows) { results++; return wrap(ResultSet.class, rows); }
                if (name.equals("close")) {
                    if (type == Connection.class) connectionCloses++;
                    if (type == PreparedStatement.class) statementCloses++;
                    if (type == ResultSet.class) {
                        resultCloses++;
                        if (failResultClose) { failResultClose = false; throw new SQLException("Injected result close failure"); }
                    }
                }
                return result;
            }));
        }
        void assertClosed() {
            assertEquals(prepares, statementCloses, "Prepared statement ownership");
            assertEquals(results, resultCloses, "Result set ownership");
            assertEquals(connections, connectionCloses, "Connection ownership");
        }
    }
}
