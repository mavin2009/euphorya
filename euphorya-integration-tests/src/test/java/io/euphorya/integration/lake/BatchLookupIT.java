package io.euphorya.integration.lake;

import io.euphorya.algebra.QueryRequest;
import io.euphorya.connectors.*;
import io.euphorya.engine.EuphoryaEngine;
import io.euphorya.federation.*;
import io.euphorya.model.*;
import io.euphorya.source.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.lang.reflect.*;
import java.net.URI;
import java.nio.file.*;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static io.euphorya.source.QueryMetrics.Counter.*;
import static org.junit.jupiter.api.Assertions.*;

class BatchLookupIT {
    @TempDir Path directory;
    private static final Map<String,TableSource.Type> SCHEMA = Map.of("ID", TableSource.Type.INTEGER,
            "TAG", TableSource.Type.INTEGER, "NAME", TableSource.Type.TEXT);
    private static QueryBudget budget() { return new QueryBudget(8L << 20, 0, Instant.now().plusSeconds(30), () -> false); }
    private static Map<String,GraphValue> key(long id) { return Map.of("ID", new GraphValue.Integer(id)); }
    private static Probe database(boolean duplicate) throws SQLException {
        String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        try (var db = DriverManager.getConnection(url); var s = db.createStatement()) {
            s.execute("CREATE TABLE PEOPLE (ID BIGINT, TAG BIGINT, NAME VARCHAR_IGNORECASE)");
            s.execute("INSERT INTO PEOPLE VALUES (1,7,'Ada'),(2,7,'Bob'),(3,8,NULL)");
            if (duplicate) s.execute("INSERT INTO PEOPLE VALUES (1,7,'Ada')");
        }
        return new Probe(url);
    }
    private static TableSource table(Probe probe, JdbcConnector.BatchOptions batch) {
        return new JdbcConnector().table(probe::open, "PEOPLE", SCHEMA, new JdbcConnector.Options(16, 4, true, batch));
    }
    private static Map<TableSource.ProbeRow,Long> read(TableSource.Snapshot snapshot, Set<String> columns,
            List<Map<String,GraphValue>> probes, boolean batch, QueryMetrics metrics) {
        var bag = new HashMap<TableSource.ProbeRow,Long>();
        if (batch) {
            try (var rows = snapshot.scanBatch(columns, probes, budget(), metrics)) {
                rows.forEachRemaining(row -> bag.merge(row, 1L, Long::sum));
            }
        } else for (int i = 0; i < probes.size(); i++) {
            int index = i;
            try (var rows = snapshot.scan(columns, probes.get(i), budget(), metrics)) {
                rows.forEachRemaining(row -> bag.merge(new TableSource.ProbeRow(index, row), 1L, Long::sum));
            }
        }
        released(metrics); return bag;
    }
    private static void released(QueryMetrics metrics) {
        assertEquals(0, metrics.retainedBytes()); assertEquals(metrics.count(CURSORS_OPENED), metrics.count(CURSORS_CLOSED));
    }
    @Test void jdbcBatchesPreserveCorrelatedBagsNullsCompositeKeysAndExactCollation() throws Exception {
        var probe = database(true);
        var pattern = List.of(key(1), key(1), key(9), Map.<String,GraphValue>of("NAME", GraphValue.Null.INSTANCE),
                Map.<String,GraphValue>of("NAME", new GraphValue.Text("ada")),
                Map.<String,GraphValue>of("ID", new GraphValue.Integer(2), "TAG", new GraphValue.Integer(7)),
                Map.<String,GraphValue>of("ID", new GraphValue.Integer(2), "TAG", new GraphValue.Integer(8)), key(3));
        var probes = new ArrayList<Map<String,GraphValue>>(); for (int i = 0; i < 8; i++) probes.addAll(pattern);
        try (var snapshot = table(probe, JdbcConnector.BatchOptions.defaults()).open(budget())) {
            for (var columns : List.of(Set.of("NAME"), Set.<String>of(), SCHEMA.keySet())) {
                var expected = read(snapshot, columns, probes, false, new QueryMetrics());
                int before = probe.executions; var metrics = new QueryMetrics();
                var actual = read(snapshot, columns, probes, true, metrics);
                assertEquals(expected, actual); assertEquals(56, actual.values().stream().mapToLong(Long::longValue).sum());
                assertEquals(2, probe.executions - before); assertEquals(2, metrics.count(SQL_BATCH_READS));
                assertEquals(64, metrics.count(TABLE_BATCH_REQUESTS)); assertEquals(32, snapshot.batchAccess().maxRequestsPerRead());
                assertTrue(actual.keySet().stream().noneMatch(row -> row.requestIndex() % 8 == 4), "Collation supersets must be rechecked");
            }
        }
        probe.assertClosed();
        System.out.println("table_batch requests=64 scalar_reads=64 combined_reads=2 exact_bags=true");
    }
    @Test void chunkLimitsAndStatementReuseRemainBounded() throws Exception {
        for (var limit : List.of(new JdbcConnector.BatchOptions(2, 256, 32768),
                new JdbcConnector.BatchOptions(64, 3, 32768), new JdbcConnector.BatchOptions(64, 256, 256))) {
            var probe = database(false); var metrics = new QueryMetrics();
            var probes = Collections.nCopies(6, Map.<String,GraphValue>of("ID", new GraphValue.Integer(1), "TAG", new GraphValue.Integer(7)));
            try (var snapshot = table(probe, limit).open(budget())) {
                assertEquals(6, read(snapshot, Set.of("NAME"), probes, true, metrics).size());
                assertTrue(probe.executions > 1); assertEquals(probe.executions, metrics.count(SQL_BATCH_READS));
                assertTrue(probe.sql.stream().allMatch(sql -> sql.length() <= limit.maxSqlChars()));
                assertTrue(probe.sql.stream().allMatch(sql -> sql.chars().filter(c -> c == '?').count() <= limit.maxParameters()));
                assertTrue(probe.sql.stream().allMatch(sql -> sql.split(" UNION ALL ").length <= limit.maxRequests()));
                assertTrue(metrics.count(SQL_STATEMENT_REUSES) > 0);
            }
            probe.assertClosed();
        }
    }
    @Test void closingAndCancellingNeverStartsLaterChunks() throws Exception {
        for (boolean cancel : List.of(false, true)) {
            var probe = database(false); var metrics = new QueryMetrics(); var cancelled = new AtomicBoolean();
            var b = new QueryBudget(8L << 20, 0, Instant.now().plusSeconds(30), cancelled::get);
            try (var snapshot = table(probe, new JdbcConnector.BatchOptions(1, 8, 1024)).open(budget())) {
                try (var rows = snapshot.scanBatch(Set.of("NAME"), List.of(key(1), key(2)), b, metrics)) {
                    assertEquals(0, probe.executions); rows.next();
                    if (cancel) { cancelled.set(true); assertThrows(IllegalStateException.class, rows::hasNext); }
                }
                assertEquals(1, probe.executions); released(metrics);
            }
            probe.assertClosed();
        }
    }
    @Test void laterChunkFailureIsNotRetriedAndHealthyQueriesRecover() throws Exception {
        var probe = database(false); var metrics = new QueryMetrics();
        try (var snapshot = table(probe, new JdbcConnector.BatchOptions(1, 8, 1024)).open(budget())) {
            probe.failExecution = 2;
            try (var rows = snapshot.scanBatch(Set.of("NAME"), List.of(key(1), key(2), key(3)), budget(), metrics)) {
                assertEquals(new GraphValue.Text("Ada"), rows.next().values().get("NAME"));
                assertThrows(IllegalStateException.class, rows::hasNext);
            }
            assertEquals(2, probe.executions); released(metrics);
            assertEquals(1, read(snapshot, Set.of("NAME"), List.of(key(2)), true, metrics).size());
            assertEquals(2, probe.prepares, "Failed statement must be discarded");
        }
        probe.assertClosed();
    }
    @Test void resultCloseFailureDiscardsLeaseAndReleasesRequestMemory() throws Exception {
        var probe = database(false); var metrics = new QueryMetrics();
        try (var snapshot = table(probe, JdbcConnector.BatchOptions.defaults()).open(budget())) {
            var rows = snapshot.scanBatch(Set.of(), List.of(key(1), key(2)), budget(), metrics); rows.next();
            probe.failClose = true; assertThrows(IllegalStateException.class, rows::close); released(metrics);
            assertEquals(1, read(snapshot, Set.of(), List.of(key(1)), true, metrics).size());
        }
        probe.assertClosed();
    }
    @Test void limitsAndOversizedSingleProbeFailExplicitly() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> new JdbcConnector.BatchOptions(0, 1, 256));
        assertThrows(IllegalArgumentException.class, () -> new JdbcConnector.BatchOptions(65, 1, 256));
        assertThrows(IllegalArgumentException.class, () -> new JdbcConnector.BatchOptions(1, 0, 256));
        assertThrows(IllegalArgumentException.class, () -> new JdbcConnector.BatchOptions(1, 1, 255));
        var probe = database(false); var metrics = new QueryMetrics();
        try (var snapshot = table(probe, new JdbcConnector.BatchOptions(2, 1, 1024)).open(budget())) {
            var bindings = Map.<String,GraphValue>of("ID", new GraphValue.Integer(1), "TAG", new GraphValue.Integer(7));
            assertThrows(IllegalStateException.class, () -> read(snapshot, Set.of(), List.of(bindings), true, metrics));
            assertEquals(0, probe.prepares); assertEquals(0, probe.executions); released(metrics);
        }
        probe.assertClosed();
    }
    @Test void registeredCsvAndJdbcBatchesShareSnapshotsWithBothGraphLanguages() throws Exception {
        var probe = database(false); var file = directory.resolve("people.csv");
        Files.writeString(file, "ID,TAG,NAME\n1,7,Ada\n2,7,Bob\n3,8,\\N\n");
        for (boolean sql : List.of(false, true)) {
            TableSource source = sql ? table(probe, JdbcConnector.BatchOptions.defaults()) : new CsvConnector().table(file, SCHEMA);
            var registration = AutoCatalog.builder("urn:batch:", "g").add(
                    new SourceSpec("data", sql ? SourceSpec.Kind.JDBC : SourceSpec.Kind.CSV, sql ? URI.create("urn:db") : file.toUri(), Map.of()),
                    "PEOPLE", source, List.of("ID"), List.of()).build();
            var table = new FederatedSession.Table("data", "PEOPLE"); var metrics = new QueryMetrics();
            try (var session = registration.open(budget())) {
                assertEquals(sql ? 32 : 1, session.batchAccess().get(table).maxRequestsPerRead());
                try (var rows = session.scanBatch(table, Set.of("NAME"), List.of(key(1), key(2), key(1)), budget(), metrics)) {
                    var result = new ArrayList<TableSource.ProbeRow>(); rows.forEachRemaining(result::add); assertEquals(3, result.size());
                }
                released(metrics); assertTrue(session.cardinalities().get(table).exactRows().isEmpty());
                var engine = new EuphoryaEngine(session.rdf("default", null), session.graph("g"));
                var queries = List.of(QueryRequest.sparql("SELECT ?name WHERE {?s <urn:batch:data/PEOPLE/column/NAME> ?name}", "urn:batch:"),
                        QueryRequest.cypher("MATCH (n:PEOPLE) RETURN n.NAME AS name", "g"));
                for (int i = 0; i < queries.size(); i++) try (var rows = engine.query(queries.get(i), budget())) {
                    var result = new ArrayList<QueryRow>(); rows.forEachRemaining(result::add);
                    assertEquals(i == 0 ? 2 : 3, result.size()); released(rows.metrics());
                }
                var unopened = session.scanBatch(table, Set.of(), List.of(key(1)), budget(), metrics);
                session.close(); assertFalse(unopened.hasNext()); released(metrics);
            }
        }
        probe.assertClosed();
    }
    private static final class Probe {
        final String url; final List<String> sql = new ArrayList<>();
        int executions, prepares, statementCloses, results, resultCloses, connections, connectionCloses, failExecution;
        boolean failClose;
        Probe(String url) { this.url = url; }
        Connection open() throws SQLException { connections++; return wrap(Connection.class, DriverManager.getConnection(url)); }
        <T> T wrap(Class<T> type, T delegate) {
            return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> {
                String name = method.getName();
                if (type == PreparedStatement.class && name.equals("executeQuery")) {
                    executions++; if (executions == failExecution) throw new SQLException("Injected chunk failure");
                }
                Object result;
                try { result = method.invoke(delegate, args); } catch (InvocationTargetException e) { throw e.getCause(); }
                if (name.equals("prepareStatement")) { prepares++; sql.add((String)args[0]); return wrap(PreparedStatement.class, (PreparedStatement)result); }
                if (name.equals("executeQuery") && result instanceof ResultSet rows) { results++; return wrap(ResultSet.class, rows); }
                if (name.equals("close")) {
                    if (type == Connection.class) connectionCloses++;
                    if (type == PreparedStatement.class) statementCloses++;
                    if (type == ResultSet.class) {
                        resultCloses++; if (failClose) { failClose = false; throw new SQLException("Injected close failure"); }
                    }
                }
                return result;
            }));
        }
        void assertClosed() {
            assertEquals(prepares, statementCloses); assertEquals(results, resultCloses); assertEquals(connections, connectionCloses);
        }
    }
}
