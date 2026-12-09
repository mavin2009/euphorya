package io.euphorya.integration.lake;
import io.euphorya.engine.*;
import io.euphorya.federation.*;
import io.euphorya.connectors.*;
import io.euphorya.rdf.memory.MemoryRdfDataset;
import io.euphorya.model.*;
import io.euphorya.source.*;
import io.euphorya.algebra.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.*;
import java.sql.*;
import static org.junit.jupiter.api.Assertions.*;
import static io.euphorya.source.QueryMetrics.Counter.*;
class FederatedQueryIT {
    @TempDir Path directory;
    static final Term.Iri STRING=new Term.Iri("http://www.w3.org/2001/XMLSchema#string");
    static final Map<String,TableSource.Type> PEOPLE=Map.of("id",TableSource.Type.INTEGER,"name",TableSource.Type.TEXT,"unused",TableSource.Type.TEXT);
    static final Map<String,TableSource.Type> EDGES=Map.of("id",TableSource.Type.INTEGER,"start",TableSource.Type.INTEGER,"end",TableSource.Type.INTEGER);
    static QueryBudget budget(){return new QueryBudget(16L<<20,0,Instant.now().plusSeconds(30),()->false);}
    static Term.Iri iri(String text){return new Term.Iri("urn:"+text);}
    static Catalog catalog(SourceSpec.Kind kind){
        var sources=Map.of("people",new SourceSpec("people",kind,java.net.URI.create("urn:people"),Map.of()),"edges",new SourceSpec("edges",kind,java.net.URI.create("urn:edges"),Map.of()));
        var rdf=new GraphMapping("names","people","people",new GraphScope.Default(),new GraphMapping.TermMap.IriTemplate("urn:person:{id}"),
                List.of(new GraphMapping.Property(iri("name"),new GraphMapping.TermMap.LiteralColumn("name",STRING,Optional.empty()))),List.of("id"));
        var nodes=new PropertyGraphMapping.Nodes("persons","people","people","g",List.of("id"),Set.of("Person"),Map.of("name","name"));
        var edges=new PropertyGraphMapping.Relationships("knows","edges","edges","g",List.of("id"),"KNOWS",new PropertyGraphMapping.Endpoint("persons",List.of("start")),new PropertyGraphMapping.Endpoint("persons",List.of("end")),Map.of());
        return new Catalog(1,sources,List.of(rdf,nodes,edges));
    }
    Map<FederatedSession.Table,TableSource> csv() throws Exception {
        Files.writeString(directory.resolve("people.csv"),"id,name,unused\r\n1,\"Ada, A\",large\r\n2,Bob,large\r\n3,\\N,large\r\n4,\"\",large\r\n");
        Files.writeString(directory.resolve("edges.csv"),"id,start,end\r\n1,1,2\r\n2,1,2\r\n3,2,2\r\n");
        var connector=new CsvConnector();return Map.of(new FederatedSession.Table("people","people"),connector.table(directory.resolve("people.csv"),PEOPLE),new FederatedSession.Table("edges","edges"),connector.table(directory.resolve("edges.csv"),EDGES));
    }
    static List<QueryRow> results(EuphoryaEngine engine,QueryRequest query){try(var execution=engine.query(query,budget())){var rows=new ArrayList<QueryRow>();execution.forEachRemaining(rows::add);assertEquals(execution.metrics().count(CURSORS_OPENED),execution.metrics().count(CURSORS_CLOSED));assertEquals(0,execution.metrics().retainedBytes());return rows;}}
    @Test void graphConstructionJoinsCsvAndNativeDataWithoutWrites() throws Exception {
        var tables = csv();
        var nativeData = new MemoryRdfDataset("default", List.of(Quad.triple(iri("person:1"), iri("status"), iri("active"))));
        try (var session = FederatedSession.open(catalog(SourceSpec.Kind.CSV), tables, budget())) {
            var engine = new EuphoryaEngine(session.rdf("default", nativeData), session.graph("g"));
            try (var triples = engine.construct(QueryRequest.sparql(
                    "CONSTRUCT {?p <urn:activeName> ?name} WHERE {?p <urn:name> ?name . ?p <urn:status> <urn:active>}", "urn:base:"), budget())) {
                assertEquals(Quad.triple(iri("person:1"), iri("activeName"), new Term.Literal("Ada, A", STRING, Optional.empty())), triples.next());
                assertFalse(triples.hasNext());
                assertEquals(0, triples.metrics().retainedBytes());
                assertEquals(triples.metrics().count(CURSORS_OPENED), triples.metrics().count(CURSORS_CLOSED));
            }
            var graph = engine.queryGraph(QueryRequest.cypher("MATCH (a:Person)-[r:KNOWS]->(b:Person) RETURN r", "g"), budget());
            assertEquals(3, graph.edges().size()); assertEquals(2, graph.nodes().size());
            assertTrue(graph.nodes().stream().anyMatch(n -> new GraphValue.Text("Ada, A").equals(n.properties().get("name"))));
            assertEquals(graph.metrics().count(CURSORS_OPENED), graph.metrics().count(CURSORS_CLOSED));
        }
        assertEquals(1, nativeData.size());
        assertTrue(Files.readString(directory.resolve("people.csv")).contains("Ada, A"));
    }
    @Test void csvSupportsBothLanguagesAndNativeExternalJoinWithoutImport() throws Exception {
        var tables=csv();var nativeData=new MemoryRdfDataset("default",List.of(Quad.triple(iri("person:1"),iri("status"),iri("active"))));
        Set<String> files;try(var paths=Files.list(directory)){files=paths.map(p->p.getFileName().toString()).collect(java.util.stream.Collectors.toSet());}
        try(var session=FederatedSession.open(catalog(SourceSpec.Kind.CSV),tables,budget())) {
            var engine=new EuphoryaEngine(session.rdf("default",nativeData),session.graph("g"));
            var names=results(engine,QueryRequest.sparql("SELECT ?name WHERE {?p <urn:name> ?name . ?p <urn:status> <urn:active>}","urn:base:"));
            assertEquals(List.of(new QueryRow(Map.of("name",new Term.Literal("Ada, A",STRING,Optional.empty())))),names);
            assertEquals(3,results(engine,QueryRequest.sparql("SELECT ?name WHERE {?p <urn:name> ?name}","urn:base:")).size());
            var graph=results(engine,QueryRequest.cypher("MATCH (p:Person) RETURN p.name AS name, p.missing AS missing","g"));
            assertEquals(4,graph.size());assertTrue(graph.stream().allMatch(r->r.values().get("missing")==GraphValue.Null.INSTANCE));
            assertTrue(graph.stream().anyMatch(r->r.values().get("name")==GraphValue.Null.INSTANCE));
            assertEquals(3,results(engine,QueryRequest.cypher("MATCH (a:Person)-[r:KNOWS]->(b:Person) RETURN a.name AS a, b.name AS b, r","g")).size());
            assertEquals(2,results(engine,QueryRequest.cypher("MATCH (a:Person)-[r:KNOWS]->(b:Person) RETURN DISTINCT a.name AS a","g")).size());
        }
        assertEquals(1,nativeData.size());try(var paths=Files.list(directory)){assertEquals(files,paths.map(p->p.getFileName().toString()).collect(java.util.stream.Collectors.toSet()));}
    }
    @Test void newCsvGenerationAppearsWithoutImportAndOldSnapshotFails() throws Exception {
        var tables=csv();try(var session=FederatedSession.open(catalog(SourceSpec.Kind.CSV),tables,budget())){
            var engine=new EuphoryaEngine(session.rdf("default",null),session.graph("g"));
            var prepared=engine.prepare(QueryRequest.sparql("SELECT ?name WHERE {<urn:person:1> <urn:name> ?name}","urn:base:"),budget());
            Files.writeString(directory.resolve("people.csv"),"id,name,unused\n1,Changed,x\n2,Bob,x\n");Files.setLastModifiedTime(directory.resolve("people.csv"),FileTime.from(Instant.now().plusSeconds(2)));
            try(var execution=prepared.execute(budget())){assertThrows(IllegalStateException.class,execution::hasNext);assertEquals(execution.metrics().count(CURSORS_OPENED),execution.metrics().count(CURSORS_CLOSED));}
        }
        try(var session=FederatedSession.open(catalog(SourceSpec.Kind.CSV),tables,budget())){
            var engine=new EuphoryaEngine(session.rdf("default",null),session.graph("g"));
            var rows=results(engine,QueryRequest.sparql("SELECT ?name WHERE {<urn:person:1> <urn:name> ?name}","urn:base:"));
            assertEquals(new Term.Literal("Changed",STRING,Optional.empty()),rows.getFirst().values().get("name"));
        }
    }
    @Test void virtualRdfDeduplicatesBeforeProjectionAndAcrossNativeUnion() throws Exception {
        var tables=csv();Files.writeString(directory.resolve("people.csv"),"id,name,unused\n1,Same,x\n1,Same,x\n2,Same,x\n");
        var duplicate=Quad.triple(iri("person:1"),iri("name"),new Term.Literal("Same",STRING,Optional.empty()));
        try(var session=FederatedSession.open(catalog(SourceSpec.Kind.CSV),tables,budget())){
            var engine=new EuphoryaEngine(session.rdf("default",new MemoryRdfDataset("default",List.of(duplicate))),session.graph("g"));
            assertEquals(2,results(engine,QueryRequest.sparql("SELECT ?name WHERE {?s <urn:name> ?name}","urn:base:")).size());
            assertEquals(1,results(engine,QueryRequest.sparql("SELECT DISTINCT ?name WHERE {?s <urn:name> ?name}","urn:base:")).size());
            try(var execution=engine.query(QueryRequest.cypher("MATCH (n:Person) RETURN n","g"),budget())){assertThrows(IllegalStateException.class,()->execution.forEachRemaining(r->{}));assertEquals(0,execution.metrics().retainedBytes());}
        }
    }
    @Test void jdbcExecutesBothLanguagesWithBoundLookupsAndProjectedSql() throws Exception {
        String url="jdbc:h2:mem:"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1";var statements=new ArrayList<String>();var opened=new java.util.concurrent.atomic.AtomicInteger();var closed=new java.util.concurrent.atomic.AtomicInteger();
        try(var db=DriverManager.getConnection(url);var s=db.createStatement()){
            s.execute("CREATE TABLE \"people\" (\"id\" BIGINT PRIMARY KEY, \"name\" VARCHAR, \"unused\" VARCHAR)");
            s.execute("CREATE TABLE \"edges\" (\"id\" BIGINT PRIMARY KEY, \"start\" BIGINT, \"end\" BIGINT)");
            s.execute("INSERT INTO \"people\" VALUES(1,'Ada','payload'),(2,'Bob','payload'),(3,NULL,'payload')");
            s.execute("INSERT INTO \"edges\" VALUES(1,1,2),(2,1,2)");
        }
        JdbcConnector.Connections factory=()->{opened.incrementAndGet();var db=DriverManager.getConnection(url);return (Connection)java.lang.reflect.Proxy.newProxyInstance(Connection.class.getClassLoader(),new Class<?>[]{Connection.class},(proxy,method,args)->{
            if(method.getName().equals("prepareStatement"))statements.add((String)args[0]);if(method.getName().equals("close"))closed.incrementAndGet();
            try{return method.invoke(db,args);}catch(java.lang.reflect.InvocationTargetException e){throw e.getCause();}});};
        var jdbc=new JdbcConnector();var tables=Map.of(new FederatedSession.Table("people","people"),jdbc.table(factory,"people",PEOPLE),new FederatedSession.Table("edges","edges"),jdbc.table(factory,"edges",EDGES));
        try(var session=FederatedSession.open(catalog(SourceSpec.Kind.JDBC),tables,budget())){
            var engine=new EuphoryaEngine(session.rdf("default",null),session.graph("g"));
            var names=results(engine,QueryRequest.sparql("SELECT ?name WHERE {<urn:person:1> <urn:name> ?name}","urn:base:"));assertEquals(1,names.size());
            try(var execution=engine.query(QueryRequest.cypher("MATCH (a:Person)-[r:KNOWS]->(b:Person) RETURN a.name AS a, b.name AS b, r","g"),budget())){
                var rows=new ArrayList<QueryRow>();execution.forEachRemaining(rows::add);assertEquals(2,rows.size());assertTrue(execution.metrics().count(SQL_PUSHDOWNS)>0);assertEquals(0,execution.metrics().retainedBytes());assertEquals(execution.metrics().count(CURSORS_OPENED),execution.metrics().count(CURSORS_CLOSED));}
        }
        assertEquals(opened.get(),closed.get());assertTrue(statements.stream().allMatch(s->s.startsWith("SELECT ")&&!s.contains("unused")));assertTrue(statements.stream().anyMatch(s->s.contains(" = ?")));
        try(var db=DriverManager.getConnection(url);var s=db.createStatement();var r=s.executeQuery("SELECT COUNT(*) FROM \"people\"")){r.next();assertEquals(3,r.getInt(1));}
    }
}
