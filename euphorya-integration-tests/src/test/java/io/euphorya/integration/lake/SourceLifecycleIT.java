package io.euphorya.integration.lake;
import io.euphorya.engine.*;
import io.euphorya.federation.*;
import io.euphorya.connectors.*;
import io.euphorya.model.*;
import io.euphorya.source.*;
import io.euphorya.algebra.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.time.Instant;
import java.sql.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.jupiter.api.Assertions.*;
import static io.euphorya.source.QueryMetrics.Counter.*;
class SourceLifecycleIT {
    @TempDir Path directory;
    static QueryBudget budget(){return FederatedQueryIT.budget();}
    @Test void csvQuotesMultilineEmptyNullAndProjectionAreDecodedExactly() throws Exception {
        var file=directory.resolve("data.csv");Files.writeString(file,"id,name,unused\r\n1,\"A, \"\"quoted\"\"\r\nline\",not-an-integer\r\n2,,bad\r\n3,\\N,bad\r\n");
        var source=new CsvConnector().table(file,Map.of("id",TableSource.Type.INTEGER,"name",TableSource.Type.TEXT,"unused",TableSource.Type.INTEGER));
        var metrics=new QueryMetrics();try(var snapshot=source.open(budget());var rows=snapshot.scan(Set.of("name"),Map.of(),budget(),metrics)){
            assertEquals(new GraphValue.Text("A, \"quoted\"\r\nline"),rows.next().get("name"));
            assertEquals(new GraphValue.Text(""),rows.next().get("name"));assertEquals(GraphValue.Null.INSTANCE,rows.next().get("name"));assertFalse(rows.hasNext());
            assertEquals(3,metrics.count(TABLE_VALUES));assertEquals(TableSource.Consistency.FILE_GENERATION_CHECKED,snapshot.consistency());}
        assertEquals(metrics.count(CURSORS_OPENED),metrics.count(CURSORS_CLOSED));
    }
    @Test void csvCancellationAndMalformedDataCloseReadersAndLimitZeroDoesNoScan() throws Exception {
        var file=directory.resolve("data.csv");Files.writeString(file,"id,name,unused\n1,A,x\n2,B,y\n");
        var source=new CsvConnector().table(file,FederatedQueryIT.PEOPLE);var cancel=new AtomicBoolean();var budget=new QueryBudget(1L<<20,0,Instant.now().plusSeconds(30),cancel::get);var metrics=new QueryMetrics();
        try(var snapshot=source.open(budget);var rows=snapshot.scan(Set.of("id"),Map.of(),budget,metrics)){rows.next();cancel.set(true);assertThrows(IllegalStateException.class,rows::hasNext);assertEquals(metrics.count(CURSORS_OPENED),metrics.count(CURSORS_CLOSED));}
        Files.writeString(file,"id,name,unused\n1,\"unterminated");
        var sources=Map.of(new FederatedSession.Table("people","people"),source,new FederatedSession.Table("edges","edges"),new CsvConnector().table(file,FederatedQueryIT.EDGES));
        try(var session=FederatedSession.open(FederatedQueryIT.catalog(SourceSpec.Kind.CSV),sources,budget())){
            var engine=new EuphoryaEngine(session.rdf("default",null),session.graph("g"));
            for(var query:List.of(QueryRequest.sparql("SELECT ?n WHERE {?s <urn:name> ?n} LIMIT 0","urn:base:"),QueryRequest.cypher("MATCH (n:Person) RETURN n LIMIT 0","g")))
                try(var execution=engine.query(query,budget())){assertFalse(execution.hasNext());assertEquals(0,execution.metrics().count(TABLE_SCANS));}
            var plan=engine.prepare(QueryRequest.sparql("SELECT ?n WHERE {?s <urn:name> ?n}","urn:base:"),budget());
            try(var execution=plan.execute(budget())){assertThrows(RuntimeException.class,execution::hasNext);assertEquals(0,execution.metrics().retainedBytes());assertEquals(execution.metrics().count(CURSORS_OPENED),execution.metrics().count(CURSORS_CLOSED));}
        }
    }
    @Test void jdbcSnapshotCloseOwnsCursorsAndQueriesRejectExpiredSnapshots() throws Exception {
        String url="jdbc:h2:mem:"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1";
        try(var c=DriverManager.getConnection(url);var s=c.createStatement()){s.execute("CREATE TABLE T (ID BIGINT)");s.execute("INSERT INTO T VALUES(1),(2)");}
        var source=new JdbcConnector().table(()->DriverManager.getConnection(url),"T",Map.of("ID",TableSource.Type.INTEGER));var metrics=new QueryMetrics();
        var snapshot=source.open(budget());var cursor=snapshot.scan(Set.of("ID"),Map.of(),budget(),metrics);cursor.next();snapshot.close();
        assertEquals(metrics.count(CURSORS_OPENED),metrics.count(CURSORS_CLOSED));assertFalse(cursor.hasNext());assertThrows(IllegalStateException.class,()->snapshot.scan(Set.of("ID"),Map.of(),budget(),metrics));
        assertThrows(IllegalArgumentException.class,()->new JdbcConnector().table(()->DriverManager.getConnection(url),"T; DROP TABLE T",Map.of("ID",TableSource.Type.INTEGER)));
    }
    @Test void sparqlJoinsCsvAndSqlSourcesInOneQueryWithoutNativeMaterialization() throws Exception {
        var file=directory.resolve("people.csv");Files.writeString(file,"id,name,unused\n1,Ada,x\n2,Bob,y\n");
        String url="jdbc:h2:mem:"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1";
        try(var c=DriverManager.getConnection(url);var s=c.createStatement()){s.execute("CREATE TABLE STATUS (ID BIGINT, STATE VARCHAR)");s.execute("INSERT INTO STATUS VALUES(1,'active'),(2,'inactive')");}
        var initial=FederatedQueryIT.catalog(SourceSpec.Kind.CSV);var sources=new HashMap<>(initial.sources());sources.put("status",new SourceSpec("status",SourceSpec.Kind.JDBC,java.net.URI.create("urn:status"),Map.of()));
        var mappings=new ArrayList<VirtualGraphMapping>();mappings.add(initial.mappings().getFirst());
        mappings.add(new GraphMapping("status","status","STATUS",new GraphScope.Default(),new GraphMapping.TermMap.IriTemplate("urn:person:{ID}"),
                List.of(new GraphMapping.Property(FederatedQueryIT.iri("status"),new GraphMapping.TermMap.IriTemplate("urn:{STATE}"))),List.of("ID")));
        var tables=Map.of(new FederatedSession.Table("people","people"),new CsvConnector().table(file,FederatedQueryIT.PEOPLE),new FederatedSession.Table("status","STATUS"),new JdbcConnector().table(()->DriverManager.getConnection(url),"STATUS",Map.of("ID",TableSource.Type.INTEGER,"STATE",TableSource.Type.TEXT)));
        try(var session=FederatedSession.open(new Catalog(2,sources,mappings),tables,budget())){
            assertEquals(Set.of(TableSource.Consistency.FILE_GENERATION_CHECKED,TableSource.Consistency.SOURCE_TRANSACTION),new HashSet<>(session.consistency().values()));
            var engine=new EuphoryaEngine(session.rdf("default",null));
            var rows=FederatedQueryIT.results(engine,QueryRequest.sparql("SELECT ?name WHERE {?s <urn:name> ?name . ?s <urn:status> <urn:active>}","urn:base:"));
            assertEquals(List.of(new QueryRow(Map.of("name",new Term.Literal("Ada",FederatedQueryIT.STRING,Optional.empty())))),rows);
        }
        try(var paths=Files.list(directory)){assertEquals(List.of(file),paths.toList());}
    }
    @Test void compositeVirtualNodeIdentitiesAreUnambiguousAndStableAcrossSessions() throws Exception {
        var file=directory.resolve("keys.csv");Files.writeString(file,"a,b,name\nx:y,z,First\nx,y:z,Second\n");
        var schema=Map.of("a",TableSource.Type.TEXT,"b",TableSource.Type.TEXT,"name",TableSource.Type.TEXT);
        var mapping=new PropertyGraphMapping.Nodes("nodes","keys","keys","g",List.of("a","b"),Set.of("Item"),Map.of("name","name"));
        var catalog=new Catalog(1,Map.of("keys",new SourceSpec("keys",SourceSpec.Kind.CSV,file.toUri(),Map.of())),List.of(mapping));
        var tables=Map.of(new FederatedSession.Table("keys","keys"),new CsvConnector().table(file,schema));
        List<QueryRow> previous=null;
        for(int run=0;run<2;run++)try(var session=FederatedSession.open(catalog,tables,budget())){
            var engine=new EuphoryaEngine(null,session.graph("g"));var rows=FederatedQueryIT.results(engine,QueryRequest.cypher("MATCH (n:Item) RETURN n, n.name AS name","g"));
            assertEquals(2,rows.stream().map(r->r.values().get("n")).distinct().count());if(previous!=null)assertEquals(previous,rows);previous=rows;
        }
    }
    @Test void virtualRdfBudgetAndDanglingPropertyEndpointsFailWithCleanup() throws Exception {
        var people=directory.resolve("people.csv");var edges=directory.resolve("edges.csv");
        Files.writeString(people,"id,name,unused\n1,Ada,x\n");Files.writeString(edges,"id,start,end\n1,1,99\n");
        var connector=new CsvConnector();var tables=Map.of(new FederatedSession.Table("people","people"),connector.table(people,FederatedQueryIT.PEOPLE),new FederatedSession.Table("edges","edges"),connector.table(edges,FederatedQueryIT.EDGES));
        try(var session=FederatedSession.open(FederatedQueryIT.catalog(SourceSpec.Kind.CSV),tables,budget())){
            var engine=new EuphoryaEngine(session.rdf("default",null),session.graph("g"));
            for(var request:List.of(QueryRequest.sparql("SELECT ?name WHERE {?s <urn:name> ?name}","urn:base:"),QueryRequest.cypher("MATCH (a:Person)-[r:KNOWS]->(b:Person) RETURN b","g"))){
                var allowance=request.language()==QueryLanguage.SPARQL_11?new QueryBudget(1,0,Instant.now().plusSeconds(30),()->false):budget();
                try(var execution=engine.query(request,allowance)){assertThrows(IllegalStateException.class,()->execution.forEachRemaining(row->{}));assertEquals(0,execution.metrics().retainedBytes());assertEquals(execution.metrics().count(CURSORS_OPENED),execution.metrics().count(CURSORS_CLOSED));}
            }
        }
    }
}
