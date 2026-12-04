package io.euphorya.integration.lake;

import io.euphorya.algebra.*;
import io.euphorya.connectors.*;
import io.euphorya.connectors.parquet.ParquetTableSource;
import io.euphorya.engine.*;
import io.euphorya.federation.*;
import io.euphorya.model.*;
import io.euphorya.rdf.memory.MemoryRdfDataset;
import io.euphorya.source.*;
import org.apache.parquet.hadoop.example.ExampleParquetWriter;
import org.apache.parquet.example.data.simple.SimpleGroupFactory;
import org.apache.parquet.io.LocalOutputFile;
import org.apache.parquet.schema.MessageTypeParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.net.URI;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;
import static io.euphorya.source.QueryMetrics.Counter.*;

class MaterializedFederationIT {
    @TempDir Path dir;
    private static QueryBudget budget(){return new QueryBudget(64L<<20,0,Instant.now().plusSeconds(60),()->false);}
    private static Term.Iri iri(String value){return new Term.Iri(value);}
    private static Term.Literal text(String value){return new Term.Literal(value,iri("http://www.w3.org/2001/XMLSchema#string"),Optional.empty());}
    private static SourceSpec spec(String id,SourceSpec.Kind kind){return new SourceSpec(id,kind,URI.create("urn:test:"+id),Map.of());}
    private static List<QueryRow> rows(MaterializedResult result,Map<String,QueryValue> bound){try(var cursor=result.lookup(bound,budget())){var rows=new ArrayList<QueryRow>();cursor.forEachRemaining(rows::add);return rows;}}
    private static final class Observed implements TableSource {
        final TableSource table;final AtomicInteger scans=new AtomicInteger();
        Observed(TableSource table){this.table=table;}
        public Map<String,Type> schema(){return table.schema();}public List<String> primaryKey(){return table.primaryKey();}
        public Snapshot open(QueryBudget budget){var input=table.open(budget);return new Snapshot(){
            public String version(){return input.version();}public Optional<DataVersion> dataVersion(){return input.dataVersion();}
            public PlanningVersion planningVersion(){return input.planningVersion();}public Consistency consistency(){return input.consistency();}
            public Map<String,Type> schema(){return input.schema();}public long estimatedRows(){return input.estimatedRows();}
            public Set<String> lookupColumns(){return input.lookupColumns();}public double lookupSetupCost(String c){return input.lookupSetupCost(c);}
            public double estimatedLookupRows(String c){return input.estimatedLookupRows(c);}
            public CloseableIterator<Map<String,GraphValue>> scan(Set<String> columns,Map<String,GraphValue> bound,QueryBudget b,QueryMetrics metrics){scans.incrementAndGet();return input.scan(columns,bound,b,metrics);}
            public void close(){input.close();}
        };}
    }
    private Path parquet() throws Exception {
        var file=dir.resolve("scores.parquet");var schema=MessageTypeParser.parseMessageType("message scores { required binary id (STRING); required int64 score; }");var groups=new SimpleGroupFactory(schema);
        try(var writer=ExampleParquetWriter.builder(new LocalOutputFile(file)).withType(schema).build()) {
            for(int i=0;i<20;i++)writer.write(groups.newGroup().append("id","p"+i).append("score",100L+i));
        }
        return file;
    }
    @Test void oneMaterializedJoinSpansCsvJdbcParquetAndNativeRdfWithoutRepeatingSourceReads() throws Exception {
        var csvFile=dir.resolve("people.csv");var csv=new StringBuilder("id,name\n");for(int i=0;i<20;i++)csv.append("p").append(i).append(",Person ").append(i).append('\n');Files.writeString(csvFile,csv);
        var parquetFile=parquet();String url="jdbc:h2:mem:"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1";
        try(var db=DriverManager.getConnection(url);var stmt=db.createStatement()) {
            stmt.execute("CREATE TABLE LOCATIONS(ID VARCHAR PRIMARY KEY, CITY VARCHAR)");
            for(int i=0;i<20;i++)stmt.execute("INSERT INTO LOCATIONS VALUES ('p"+i+"','"+(i%2==0?"London":"Paris")+"')");
            var people=new Observed(new CsvConnector().automaticTable(csvFile,1<<20,budget()));
            var locations=new Observed(new JdbcConnector().table(()->DriverManager.getConnection(url),"LOCATIONS"));
            var scores=new Observed(ParquetTableSource.discover(parquetFile,budget()));
            var registration=AutoCatalog.builder("urn:lake:","default").add(spec("csv",SourceSpec.Kind.CSV),"people",people)
                    .add(spec("sql",SourceSpec.Kind.JDBC),"locations",locations).add(spec("parquet",SourceSpec.Kind.PARQUET),"scores",scores).build();
            var nativeData=new MemoryRdfDataset("default",List.of(Quad.triple(iri("urn:london"),iri("urn:city"),text("London")),Quad.triple(iri("urn:london"),iri("urn:region"),text("UK")),
                    Quad.triple(iri("urn:paris"),iri("urn:city"),text("Paris")),Quad.triple(iri("urn:paris"),iri("urn:region"),text("France"))));
            var request=QueryRequest.sparql("SELECT ?id ?name ?score ?region WHERE {?p <urn:lake:csv/people/column/id> ?id . ?p <urn:lake:csv/people/column/name> ?name . "
                    +"?l <urn:lake:sql/locations/column/ID> ?id . ?l <urn:lake:sql/locations/column/CITY> ?city . "
                    +"?s <urn:lake:parquet/scores/column/id> ?id . ?s <urn:lake:parquet/scores/column/score> ?score . ?c <urn:city> ?city . ?c <urn:region> ?region}","urn:lake:");
            try(var session=registration.open(budget());var cache=new MaterializedQueryCache()) {
                var engine=new EuphoryaEngine(session.rdf("default",nativeData),session.graph("default"));
                var ranked=QueryRequest.sparql(request.text().replace("SELECT ?id ?name ?score ?region","SELECT ?id ?name ?doubled ?region")
                        .replace("}"," FILTER(?score >= 110 && ?region = 'UK') BIND(?score * 2 AS ?doubled)}")+" ORDER BY DESC(?doubled) LIMIT 3","urn:lake:");
                try(var execution=engine.query(ranked,budget())){
                    var rankedRows=new ArrayList<QueryRow>();execution.forEachRemaining(rankedRows::add);
                    assertEquals(List.of(text("p18"),text("p16"),text("p14")),rankedRows.stream().map(r->r.values().get("id")).toList());
                    assertEquals(List.of("236","232","228"),rankedRows.stream().map(r->((Term.Literal)r.values().get("doubled")).lexical()).toList());
                    assertTrue(rankedRows.stream().allMatch(r->text("UK").equals(r.values().get("region"))));
                    assertEquals(0,execution.metrics().retainedBytes());
                    assertEquals(execution.metrics().count(CURSORS_OPENED),execution.metrics().count(CURSORS_CLOSED));
                }
                try(var materialized=engine.materialize(request,cache,budget())) {
                    assertEquals(20,materialized.rowCount());int csvReads=people.scans.get(),sqlReads=locations.scans.get(),parquetReads=scores.scans.get();
                    assertTrue(csvReads>0&&sqlReads>0&&parquetReads>0);
                    for(int probe=0;probe<1000;probe++){int id=probe%20;
                        try(var result=materialized.lookup(Map.of("id",text("p"+id)),budget())) {
                            var actual=result.next();assertEquals(text("Person "+id),actual.get("name").orElseThrow());
                            assertEquals(text(id%2==0?"UK":"France"),actual.get("region").orElseThrow());
                            assertEquals(new Term.Literal(Long.toString(100L+id),iri("http://www.w3.org/2001/XMLSchema#long"),Optional.empty()),actual.get("score").orElseThrow());
                            assertFalse(result.hasNext());assertEquals(1,result.metrics().count(EXAMINED));
                        }
                    }
                    try(var reused=engine.materialize(request,cache,budget())){assertEquals(20,reused.rowCount());}
                    assertEquals(csvReads,people.scans.get());assertEquals(sqlReads,locations.scans.get());assertEquals(parquetReads,scores.scans.get());
                    assertEquals(1,cache.stats().builds());assertEquals(1,cache.stats().indexBuilds());
                    System.out.printf("materialized_federation sources=csv,jdbc,parquet,native rows=20 lookups=1000 additional_source_scans=0 candidates=%d bytes=%d%n",cache.stats().examinedRows(),cache.stats().retainedBytes());
                    Files.setLastModifiedTime(parquetFile,FileTime.fromMillis(Files.getLastModifiedTime(parquetFile).toMillis()+2000));
                    assertThrows(IllegalStateException.class,()->rows(materialized,Map.of("id",text("p0"))));
                    assertThrows(IllegalStateException.class,()->engine.materialize(request,cache,budget()));
                }
            }
        }
    }
    @Test void csvGenerationChangesAndClosedSessionsInvalidateLeasesWhileReopenRebuilds() throws Exception {
        var file=dir.resolve("rows.csv");Files.writeString(file,"id,name\na,Ada\n");var source=spec("file",SourceSpec.Kind.CSV);
        var query=QueryRequest.sparql("SELECT ?name WHERE {?s <urn:lake:file/rows/column/name> ?name}","urn:lake:");
        try(var cache=new MaterializedQueryCache()) {
            var first=AutoCatalog.builder("urn:lake:","default").add(source,"rows",new CsvConnector().automaticTable(file,1<<20,budget())).build();
            try(var session=first.open(budget());var result=new EuphoryaEngine(session.rdf("default",null)).materialize(query,cache,budget())) {
                assertEquals(text("Ada"),rows(result,Map.of()).getFirst().get("name").orElseThrow());Files.writeString(file,"id,name\nb,Beatrice\n");
                assertThrows(IllegalStateException.class,()->rows(result,Map.of()));
            }
            var next=AutoCatalog.builder("urn:lake:","default").add(source,"rows",new CsvConnector().automaticTable(file,1<<20,budget())).build();
            var session=next.open(budget());var engine=new EuphoryaEngine(session.rdf("default",null));
            try(var result=engine.materialize(query,cache,budget())) {
                assertEquals(text("Beatrice"),rows(result,Map.of()).getFirst().get("name").orElseThrow());session.close();
                assertThrows(IllegalStateException.class,()->rows(result,Map.of()));assertThrows(IllegalStateException.class,()->engine.materialize(query,cache,budget()));
            } finally{session.close();}
            assertEquals(2,cache.stats().builds());
        }
    }
    @Test void cypherMaterializesRelationshipsAcrossCsvAndJdbcSources() throws Exception {
        var file=dir.resolve("people.csv");Files.writeString(file,"id,city_id,name\np1,c1,Ada\np2,c2,Bob\np3,c1,Cora\n");
        String url="jdbc:h2:mem:"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1";
        try(var db=DriverManager.getConnection(url);var statement=db.createStatement()) {
            statement.execute("CREATE TABLE CITIES(ID VARCHAR PRIMARY KEY, NAME VARCHAR)");statement.execute("INSERT INTO CITIES VALUES ('c1','London'),('c2','Paris')");
            var people=new Observed(new CsvConnector().automaticTable(file,1<<20,budget()));var cities=new Observed(new JdbcConnector().table(()->DriverManager.getConnection(url),"CITIES"));
            var mappings=List.<VirtualGraphMapping>of(new PropertyGraphMapping.Nodes("people","csv","people","default",List.of("id"),Set.of("Person"),Map.of("name","name")),
                    new PropertyGraphMapping.Nodes("cities","sql","cities","default",List.of("ID"),Set.of("City"),Map.of("name","NAME")),
                    new PropertyGraphMapping.Relationships("lives","csv","people","default",List.of("id"),"LIVES_IN",new PropertyGraphMapping.Endpoint("people",List.of("id")),new PropertyGraphMapping.Endpoint("cities",List.of("city_id")),Map.of()));
            var catalog=new Catalog(1,Map.of("csv",spec("csv",SourceSpec.Kind.CSV),"sql",spec("sql",SourceSpec.Kind.JDBC)),mappings);
            try(var session=FederatedSession.open(catalog,Map.of(new FederatedSession.Table("csv","people"),people,new FederatedSession.Table("sql","cities"),cities),budget());var cache=new MaterializedQueryCache()) {
                var engine=new EuphoryaEngine(session.rdf("default",null),session.graph("default"));var query=QueryRequest.cypher("MATCH (p:Person)-[:LIVES_IN]->(c:City) RETURN p.name AS person, c.name AS city","default");
                try(var result=engine.materialize(query,cache,budget())) {
                    assertEquals(3,result.rowCount());int scans=people.scans.get()+cities.scans.get();
                    for(int i=0;i<30;i++){var matches=rows(result,Map.of("city",new GraphValue.Text("London")));assertEquals(2,matches.size());assertEquals(Set.of(new GraphValue.Text("Ada"),new GraphValue.Text("Cora")),new HashSet<>(matches.stream().map(r->r.get("person").orElseThrow()).toList()));}
                    try(var reused=engine.materialize(query,cache,budget())){assertEquals(3,reused.rowCount());}
                    assertEquals(scans,people.scans.get()+cities.scans.get());assertEquals(1,cache.stats().builds());
                }
            }
        }
    }
    @Test void jdbcMaterializationsStayWithinTheirTransactionSnapshot() throws Exception {
        String url="jdbc:h2:mem:"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1";
        try(var db=DriverManager.getConnection(url);var stmt=db.createStatement();var cache=new MaterializedQueryCache()) {
            stmt.execute("CREATE TABLE PEOPLE(ID VARCHAR PRIMARY KEY, NAME VARCHAR)");stmt.execute("INSERT INTO PEOPLE VALUES ('1','Ada')");
            var table=new JdbcConnector().table(()->DriverManager.getConnection(url),"PEOPLE");
            var registration=AutoCatalog.builder("urn:lake:","default").add(spec("sql",SourceSpec.Kind.JDBC),"people",table).build();
            var query=QueryRequest.sparql("SELECT ?name WHERE {?s <urn:lake:sql/people/column/NAME> ?name}","urn:lake:");
            try(var first=registration.open(budget())) {
                var engine=new EuphoryaEngine(first.rdf("default",null));
                try(var original=engine.materialize(query,cache,budget())){assertEquals(text("Ada"),rows(original,Map.of()).getFirst().get("name").orElseThrow());}
                stmt.execute("UPDATE PEOPLE SET NAME='Grace'");
                try(var pinned=engine.materialize(query,cache,budget())){assertEquals(text("Ada"),rows(pinned,Map.of()).getFirst().get("name").orElseThrow());}
                try(var second=registration.open(budget());var refreshed=new EuphoryaEngine(second.rdf("default",null)).materialize(query,cache,budget())) {
                    assertEquals(text("Grace"),rows(refreshed,Map.of()).getFirst().get("name").orElseThrow());
                }
            }
            assertEquals(2,cache.stats().builds());assertEquals(1,cache.stats().hits());
        }
    }
}
