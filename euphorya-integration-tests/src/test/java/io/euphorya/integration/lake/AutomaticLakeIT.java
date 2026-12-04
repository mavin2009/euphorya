package io.euphorya.integration.lake;

import io.euphorya.algebra.*;
import io.euphorya.connectors.*;
import io.euphorya.engine.*;
import io.euphorya.federation.*;
import io.euphorya.model.*;
import io.euphorya.source.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.net.URI;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static io.euphorya.source.QueryMetrics.Counter.*;
import static io.euphorya.integration.lake.FederatedQueryIT.budget;

class AutomaticLakeIT {
    @TempDir Path directory;
    static final String NS = "urn:lake:";
    static final long INDEX_BYTES = 4L << 20;
    record Run(List<QueryRow> rows, QueryMetrics metrics, String plan) {}
    static Run execute(EuphoryaEngine engine, QueryRequest query) {
        String plan = query.language() == QueryLanguage.SPARQL_11 ? engine.prepare(query, budget()).plan().toString()
                : engine.prepareCypher(query, budget()).plan().explain();
        try (var execution = engine.query(query, budget())) {
            var rows = new ArrayList<QueryRow>(); execution.forEachRemaining(rows::add);
            assertEquals(execution.metrics().count(CURSORS_OPENED), execution.metrics().count(CURSORS_CLOSED));
            assertEquals(0, execution.metrics().retainedBytes());
            return new Run(rows, execution.metrics(), plan);
        }
    }
    static Map<QueryRow, Long> bag(List<QueryRow> rows) {
        var bag = new HashMap<QueryRow, Long>(); rows.forEach(r -> bag.merge(r, 1L, Long::sum)); return bag;
    }
    SourceSpec csvSpec() { return new SourceSpec("lake", SourceSpec.Kind.CSV, directory.toUri(), Map.of()); }
    AutoCatalog.Registration csvRegistration(boolean indexed) {
        var csv = new CsvConnector();
        var people = indexed ? csv.indexedTable(directory.resolve("people.csv"), INDEX_BYTES) : csv.table(directory.resolve("people.csv"));
        var orders = indexed ? csv.indexedTable(directory.resolve("orders.csv"), INDEX_BYTES) : csv.table(directory.resolve("orders.csv"));
        return AutoCatalog.builder(NS, "g").add(csvSpec(), "people", people)
                .add(csvSpec(), "orders", orders, orders.primaryKey(), List.of(new TableSource.ForeignKey("customer", List.of("person_id"), "people", List.of("id")))).build();
    }
    @Test void automaticMappingsAndIndexesImproveBothLanguagesWithoutCopyingPayload() throws Exception {
        var people = new StringBuilder("id,name\n");
        for (int i = 0; i < 1_000; i++) people.append(i).append(",Person").append(i).append('\n');
        var orders = new StringBuilder("id,person_id\n");
        for (int i = 0; i < 20; i++) orders.append(i).append(',').append(i % 10).append('\n');
        Files.writeString(directory.resolve("people.csv"), people); Files.writeString(directory.resolve("orders.csv"), orders);
        var sparql = QueryRequest.sparql("SELECT ?name WHERE {?o <urn:lake:lake/orders/ref/customer> ?p . ?p <urn:lake:lake/people/column/name> ?name}", NS);
        var cypher = QueryRequest.cypher("MATCH (o:orders)-[r:customer]->(p:people) RETURN p.name AS name, r", "g");
        Run scanRdf, scanGraph;
        try (var session = csvRegistration(false).open(budget())) {
            var engine = new EuphoryaEngine(session.rdf("default", null), session.graph("g"));
            scanRdf = execute(engine, sparql); scanGraph = execute(engine, cypher);
        }
        try (var session = csvRegistration(true).open(budget())) {
            var engine = new EuphoryaEngine(session.rdf("default", null), session.graph("g"));
            var indexedRdf = execute(engine, sparql); var indexedGraph = execute(engine, cypher);
            assertEquals(20, indexedRdf.rows().size()); assertEquals(20, indexedGraph.rows().size());
            assertEquals(bag(scanRdf.rows()), bag(indexedRdf.rows())); assertEquals(bag(scanGraph.rows()), bag(indexedGraph.rows()));
            assertTrue(indexedRdf.plan().contains("INDEX_NESTED_LOOP"), indexedRdf.plan());
            assertTrue(indexedRdf.metrics().count(TABLE_ROWS) < scanRdf.metrics().count(TABLE_ROWS) / 5);
            assertTrue(indexedGraph.metrics().count(TABLE_ROWS) < scanGraph.metrics().count(TABLE_ROWS) / 100);
            assertTrue(indexedGraph.metrics().count(SOURCE_INDEX_LOOKUPS) > 0);
            assertEquals(1_020, session.indexes().values().stream().mapToLong(TableSource.IndexInfo::buildRows).sum());
            assertTrue(session.indexes().values().stream().allMatch(i -> i.state() == TableSource.IndexInfo.State.READY && i.retainedBytes() <= INDEX_BYTES));
            // The same index serves another query; no rebuild or copied result cache.
            assertEquals(bag(indexedRdf.rows()), bag(execute(engine, sparql).rows()));
            System.out.printf("lake_index sparql_table_rows=%d->%d cypher_table_rows=%d->%d build_rows=1020%n",
                    scanRdf.metrics().count(TABLE_ROWS), indexedRdf.metrics().count(TABLE_ROWS), scanGraph.metrics().count(TABLE_ROWS), indexedGraph.metrics().count(TABLE_ROWS));
        }
        assertEquals(people.toString(), Files.readString(directory.resolve("people.csv")));
        assertEquals(orders.toString(), Files.readString(directory.resolve("orders.csv")));
        try (var files = Files.list(directory)) { assertEquals(2, files.count()); }
    }
    @Test void optionalUsesAutomaticCsvIndexesAndPreservesMissingNames() throws Exception {
        var people=new StringBuilder("id,name\n");
        for(int i=0;i<1000;i++) people.append(i).append(",Person").append(i).append('\n');
        var orders=new StringBuilder("id,person_id\n");
        for(int i=0;i<20;i++) orders.append(i).append(',').append(i%10).append('\n');
        orders.append("20,absent\n");
        Files.writeString(directory.resolve("people.csv"),people); Files.writeString(directory.resolve("orders.csv"),orders);
        var query=QueryRequest.sparql("SELECT ?o ?name WHERE {?o <urn:lake:lake/orders/ref/customer> ?p OPTIONAL {?p <urn:lake:lake/people/column/name> ?name}}",NS);
        Run baseline;
        try(var session=csvRegistration(false).open(budget())) {
            baseline=execute(new EuphoryaEngine(session.rdf("default",null)),query);
        }
        try(var session=csvRegistration(true).open(budget())) {
            var indexed=execute(new EuphoryaEngine(session.rdf("default",null)),query);
            assertEquals(21,indexed.rows().size()); assertEquals(bag(baseline.rows()),bag(indexed.rows()));
            assertEquals(1,indexed.rows().stream().filter(r->!r.values().containsKey("name")).count());
            assertTrue(indexed.plan().contains("indexed=true"),indexed.plan());
            assertTrue(indexed.metrics().count(TABLE_ROWS)<baseline.metrics().count(TABLE_ROWS)/100);
            assertEquals(1021,session.indexes().values().stream().mapToLong(TableSource.IndexInfo::buildRows).sum());
            System.out.printf("optional_csv table_rows=%d->%d build_rows=1021%n",baseline.metrics().count(TABLE_ROWS),indexed.metrics().count(TABLE_ROWS));
        }
        assertEquals(people.toString(),Files.readString(directory.resolve("people.csv")));
        assertEquals(orders.toString(),Files.readString(directory.resolve("orders.csv")));
        try(var files=Files.list(directory)){assertEquals(2,files.count());}
    }
    @Test void positionedReadsPreserveUnicodeMultilineDuplicatesNullsAndResiduals() throws Exception {
        var path = directory.resolve("unicode.csv");
        Files.writeString(path, "id,name,tag\r\nα,\"Ada😀\r\nA,\"\"B\"\"\",x\r\nβ,Last,y\r\nα,Again,y\r\n\\N,Null,z\r\n");
        var csv = new CsvConnector(); var schema = csv.table(path).schema();
        var plain = csv.table(path, schema); var indexed = csv.indexedTable(path, schema, Set.of("id", "tag"), INDEX_BYTES);
        try (var scan = plain.open(budget()); var seek = indexed.open(budget())) {
            var bindings = List.of(Map.of("id", (GraphValue)new GraphValue.Text("α")), Map.of("id", (GraphValue)new GraphValue.Text("β")),
                    Map.of("id", (GraphValue)GraphValue.Null.INSTANCE), Map.of("id", (GraphValue)new GraphValue.Text("absent")),
                    Map.of("id", (GraphValue)new GraphValue.Text("α"), "tag", new GraphValue.Text("y")));
            for (var binding : bindings) {
                var expected = read(scan, Set.of("name"), binding); var actual = read(seek, Set.of("name"), binding);
                assertEquals(expected, actual);
            }
            assertEquals(List.of(Map.of("name", new GraphValue.Text("Ada😀\r\nA,\"B\"")), Map.of("name", new GraphValue.Text("Again"))),
                    read(seek, Set.of("name"), bindings.getFirst()));
            assertEquals(List.of(Map.of(), Map.of()), read(seek, Set.of(), bindings.getFirst()));
        }
    }
    static List<Map<String, GraphValue>> read(TableSource.Snapshot source, Set<String> columns, Map<String, GraphValue> bindings) {
        var metrics = new QueryMetrics(); var result = new ArrayList<Map<String, GraphValue>>();
        try (var rows = source.scan(columns, bindings, budget(), metrics)) { rows.forEachRemaining(result::add); }
        assertEquals(metrics.count(CURSORS_OPENED), metrics.count(CURSORS_CLOSED)); return result;
    }
    @Test void indexBudgetFallbackAndGenerationInvalidationAreSafe() throws Exception {
        var path = directory.resolve("people.csv"); Files.writeString(path, "id,name\n1,Ada\n2,Bob\n");
        var csv = new CsvConnector();
        for(long allowance:List.of(64L,600L))try (var source = csv.indexedTable(path, allowance).open(budget())) {
            assertEquals(TableSource.IndexInfo.State.BUDGET_FALLBACK, source.indexInfo().state());
            assertEquals(0, source.indexInfo().retainedBytes()); assertTrue(source.indexedColumns().isEmpty());
            assertEquals(1, read(source, Set.of("name"), Map.of("id", new GraphValue.Text("1"))).size());
            assertEquals(1, read(source, Set.of("name"), Map.of("id", new GraphValue.Text("2"))).size());
        }
        var registration = AutoCatalog.builder(NS, "g").add(csvSpec(), "people", csv.indexedTable(path, INDEX_BYTES)).build();
        var iri = AutoCatalog.rowIri(NS, "lake", "people", List.of(new GraphValue.Text("1")));
        var query = QueryRequest.sparql("SELECT ?name WHERE {<" + iri.value() + "> <urn:lake:lake/people/column/name> ?name}", NS);
        try (var session = registration.open(budget())) {
            var engine = new EuphoryaEngine(session.rdf("default", null), session.graph("g"));
            var prepared = engine.prepare(query, budget());
            assertEquals(1, execute(engine, query).metrics().count(SOURCE_INDEX_CANDIDATES));
            var absent=execute(engine,QueryRequest.sparql("SELECT ?v WHERE {<urn:unrelated> <urn:lake:lake/people/column/name> ?v}",NS));
            assertTrue(absent.rows().isEmpty());assertEquals(0,absent.metrics().count(TABLE_SCANS));
            Files.writeString(path, "id,name\n1,Changed\n"); Files.setLastModifiedTime(path, FileTime.from(Instant.now().plusSeconds(2)));
            try (var execution = prepared.execute(budget())) {
                assertThrows(IllegalStateException.class, execution::hasNext);
                assertEquals(execution.metrics().count(CURSORS_OPENED), execution.metrics().count(CURSORS_CLOSED));
            }
        }
        try (var session = registration.open(budget())) {
            var rows = execute(new EuphoryaEngine(session.rdf("default", null), session.graph("g")), query).rows();
            assertEquals("Changed", ((Term.Literal)rows.getFirst().values().get("name")).lexical());
        }
    }
    @Test void compoundKeysAndUnusualColumnsMapWithoutFieldLevelConfiguration() throws Exception {
        var path = directory.resolve("compound.csv"); Files.writeString(path, "first key,second/name,value\na,bc,One\nab,c,Two\n");
        var csv = new CsvConnector(); var schema = csv.table(path).schema();
        var table = csv.indexedTable(path, schema, Set.of("first key"), INDEX_BYTES);
        var registration = AutoCatalog.builder(NS, "g").add(csvSpec(), "things", table, List.of("first key", "second/name"), List.of()).build();
        try (var session = registration.open(budget())) {
            var engine = new EuphoryaEngine(session.rdf("default", null), session.graph("g"));
            var iri = AutoCatalog.rowIri(NS, "lake", "things", List.of(new GraphValue.Text("a"), new GraphValue.Text("bc")));
            var query = QueryRequest.sparql("SELECT ?v WHERE {<" + iri.value() + "> <urn:lake:lake/things/column/value> ?v}", NS);
            assertEquals(1, execute(engine, query).metrics().count(TABLE_ROWS));
            assertEquals(2, execute(engine, QueryRequest.cypher("MATCH (n:things) RETURN n.value AS value", "g")).rows().size());
        }
        assertThrows(IllegalArgumentException.class, () -> AutoCatalog.builder(NS, "g").add(csvSpec(), "things", csv.table(path)));
    }
    @Test void jdbcDiscoversKeysReferencesAndTypesForBothLanguages() throws Exception {
        String url = "jdbc:h2:mem:" + UUID.randomUUID();
        try (var keeper = DriverManager.getConnection(url); var statement = keeper.createStatement()) {
            statement.execute("CREATE TABLE \"people\" (\"id\" BIGINT PRIMARY KEY, \"name\" VARCHAR)");
            statement.execute("CREATE TABLE \"orders\" (\"id\" BIGINT PRIMARY KEY, \"person_id\" BIGINT, CONSTRAINT \"customer\" FOREIGN KEY (\"person_id\") REFERENCES \"people\"(\"id\"))");
            statement.execute("INSERT INTO \"people\" VALUES (1,'Ada'), (2,'Bob')");
            statement.execute("INSERT INTO \"orders\" VALUES (10,1), (11,1), (12,NULL)");
            var jdbc = new JdbcConnector(); JdbcConnector.Connections connections = () -> DriverManager.getConnection(url);
            var people = jdbc.table(connections, "people"); var orders = jdbc.table(connections, "orders");
            assertEquals(List.of("id"), people.primaryKey()); assertEquals(TableSource.Type.INTEGER, people.schema().get("id"));
            assertEquals("customer", orders.foreignKeys().getFirst().name());
            var spec = new SourceSpec("sql", SourceSpec.Kind.JDBC, URI.create("urn:sql"), Map.of());
            var registration = AutoCatalog.builder(NS, "g").add(spec, "people", people).add(spec, "orders", orders).build();
            try (var session = registration.open(budget())) {
                var engine = new EuphoryaEngine(session.rdf("default", null), session.graph("g"));
                var rdf = execute(engine, QueryRequest.sparql("SELECT ?name WHERE {?o <urn:lake:sql/orders/ref/customer> ?p . ?p <urn:lake:sql/people/column/name> ?name}", NS));
                var graph = execute(engine, QueryRequest.cypher("MATCH (o:orders)-[r:customer]->(p:people) RETURN p.name AS name", "g"));
                assertEquals(2, rdf.rows().size()); assertEquals(2, graph.rows().size());
                assertTrue(graph.metrics().count(SQL_PUSHDOWNS) > 0);
                var optional=execute(engine,QueryRequest.sparql("SELECT ?id ?name WHERE {?o <urn:lake:sql/orders/column/id> ?id OPTIONAL {?o <urn:lake:sql/orders/ref/customer> ?p . ?p <urn:lake:sql/people/column/name> ?name}}",NS));
                assertEquals(3,optional.rows().size());
                assertEquals(1,optional.rows().stream().filter(r->!r.values().containsKey("name")).count());
                // Tiny inputs may favor a scan/hash BGP inside the OPTIONAL boundary.
                assertTrue(optional.metrics().count(TABLE_SCANS)>0);
            }
            statement.execute("CREATE TABLE \"money\" (\"id\" BIGINT PRIMARY KEY, \"value\" DECIMAL(30,10))");
            assertEquals(TableSource.Type.DECIMAL,jdbc.table(connections,"money").schema().get("value"));
        }
    }
    @Test void cancellationAndMalformedIndexBuildsFailWithoutPublishedPartialIndex() throws Exception {
        var path = directory.resolve("bad.csv"); Files.writeString(path, "id,name\n1,One\n2,Two,extra\n");
        var csv = new CsvConnector(); var factory = csv.indexedTable(path, INDEX_BYTES);
        assertThrows(IllegalArgumentException.class, () -> factory.open(budget()));
        Files.writeString(path, "id,name\n1,One\n2,Two\n");
        var checks = new java.util.concurrent.atomic.AtomicInteger();
        var cancelled = new QueryBudget(1L << 20, 0, Instant.now().plusSeconds(30), () -> checks.incrementAndGet() > 2);
        assertThrows(IllegalStateException.class, () -> factory.open(cancelled));
        try (var snapshot = factory.open(budget())) { assertEquals(2, snapshot.indexInfo().buildRows()); }
        var source = factory.open(budget()); var metrics = new QueryMetrics();
        var cursor = source.scan(Set.of("name"), Map.of("id", new GraphValue.Text("1")), budget(), metrics);
        assertTrue(cursor.hasNext()); source.close(); cursor.close();
        assertEquals(metrics.count(CURSORS_OPENED), metrics.count(CURSORS_CLOSED));
        assertThrows(IllegalStateException.class, () -> source.scan(Set.of(), Map.of(), budget(), metrics));
    }
}
