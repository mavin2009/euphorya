package io.euphorya.integration.lake;

import io.euphorya.algebra.*;
import io.euphorya.connectors.CsvConnector;
import io.euphorya.engine.*;
import io.euphorya.federation.*;
import io.euphorya.federation.enrichment.*;
import io.euphorya.model.*;
import io.euphorya.rdf.memory.MemoryRdfDataset;
import io.euphorya.source.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static io.euphorya.source.QueryMetrics.Counter.*;

class SemanticEnrichmentIT {
    @TempDir Path dir;
    static Term.Iri iri(String s){return new Term.Iri("urn:"+s);}
    static Term.Literal label(String s){return new Term.Literal(s,new Term.Iri("http://www.w3.org/1999/02/22-rdf-syntax-ns#langString"),Optional.of("en"));}
    static GraphValue.Text text(String s){return new GraphValue.Text(s);}
    static QueryBudget budget(){return new QueryBudget(8L<<20,0,Instant.now().plusSeconds(30),()->false);}
    static EnrichmentPlan plan(long bytes,int depth,int work){return new EnrichmentPlan("city",List.of(iri("label"),iri("alias")),"en",Optional.empty(),iri("type"),iri("subclass"),iri("City"),Map.of(iri("country"),iri("US")),List.of(new EnrichmentPlan.Projection("state",iri("located"),iri("State"),depth)),8,work,bytes);}
    static List<Quad> reference(){
        var rows=new ArrayList<Quad>();
        for(var entity:List.of("a","p1","p2")){rows.add(Quad.triple(iri(entity),iri("type"),iri(entity.equals("a")?"Metro":"City")));rows.add(Quad.triple(iri(entity),iri("country"),iri("US")));}
        rows.addAll(List.of(Quad.triple(iri("Metro"),iri("subclass"),iri("City")),
                Quad.triple(iri("a"),iri("label"),label("Austin")),Quad.triple(iri("a"),iri("alias"),label("ATX")),
                Quad.triple(iri("p1"),iri("label"),label("Portland")),Quad.triple(iri("p2"),iri("label"),label("Portland")),
                Quad.triple(iri("a"),iri("located"),iri("county")),Quad.triple(iri("county"),iri("located"),iri("TX")),
                Quad.triple(iri("county"),iri("located"),iri("a")), // cycle must terminate
                Quad.triple(iri("a"),iri("located"),iri("TX")), // duplicate route is one state
                Quad.triple(iri("TX"),iri("type"),iri("State")),Quad.triple(iri("TX"),iri("label"),label("Texas")),
                Quad.triple(iri("p1"),iri("located"),iri("OR")),Quad.triple(iri("OR"),iri("type"),iri("State")),Quad.triple(iri("OR"),iri("label"),label("Oregon")),
                Quad.triple(iri("novel"),iri("label"),label("Austin")),Quad.triple(iri("novel"),iri("type"),iri("Novel")),Quad.triple(iri("novel"),iri("country"),iri("US"))));
        return rows;
    }
    static List<QueryRow> query(EuphoryaEngine engine,QueryRequest query){
        try(var execution=engine.query(query,budget())){
            var rows=new ArrayList<QueryRow>();execution.forEachRemaining(rows::add);
            assertEquals(0,execution.metrics().retainedBytes());assertEquals(execution.metrics().count(CURSORS_OPENED),execution.metrics().count(CURSORS_CLOSED));return rows;
        }
    }
    static List<Map<String,GraphValue>> scan(EnrichedTable.EnrichedSnapshot snapshot,Set<String> columns,Map<String,GraphValue> bound,QueryMetrics metrics){
        try(var cursor=snapshot.scan(columns,bound,budget(),metrics)){
            var rows=new ArrayList<Map<String,GraphValue>>();cursor.forEachRemaining(rows::add);
            assertEquals(0,metrics.retainedBytes());assertEquals(metrics.count(CURSORS_OPENED),metrics.count(CURSORS_CLOSED));return rows;
        }
    }
    TableSource file(String content) throws Exception {var path=dir.resolve(UUID.randomUUID()+".csv");Files.writeString(path,content);return new CsvConnector().automaticTable(path,1<<20,budget());}
    @Test void unverifiableReferencesBypassCachingAndChangedGenerationsFailClosed() throws Exception {
        var ref=new MemoryRdfDataset("default",reference());var generation=new java.util.concurrent.atomic.AtomicInteger();
        var unverified=new RdfDataset(){
            public String name(){return "reference";}
            public String version(){return Integer.toString(generation.get());}
            public ScanSource source(LogicalPlan.Match pattern){return ref.source(pattern);}
        };
        var input=file("id,city\n1,Austin\n2,Austin\n");
        try(var view=new EnrichedTable(input,unverified,plan(1<<20,8,4096)).open(budget())){
            assertTrue(view.dataVersion().isEmpty());
            var first=new QueryMetrics();var rows=scan(view,Set.of("state"),Map.of(),first);
            var second=new QueryMetrics();assertEquals(rows,scan(view,Set.of("state"),Map.of(),second));
            assertTrue(second.count(ENRICHMENT_REFERENCE_ROWS)>0);assertEquals(0,second.count(ENRICHMENT_CACHE_HITS));
            assertTrue(second.count(ENRICHMENT_CACHE_BYPASSES)>0);assertEquals(0,view.cacheRetainedBytes());
            generation.incrementAndGet();
            assertThrows(IllegalStateException.class,view::dataVersion);
            var metrics=new QueryMetrics();try(var cursor=view.scan(Set.of("state"),Map.of(),budget(),metrics)){
                assertThrows(IllegalStateException.class,cursor::hasNext);assertEquals(0,metrics.retainedBytes());
                assertEquals(metrics.count(CURSORS_OPENED),metrics.count(CURSORS_CLOSED));
            }
        }
    }
    @Test void cityOnlyFileGainsStateAndEntityLinksInBothLanguagesWithoutImport() throws Exception {
        var path=dir.resolve("cities.csv");Files.writeString(path,"city\nAustin\nAustin\nATX\nPortland\nMissing\n\\N\n");var original=Files.readAllBytes(path);
        var ref=new MemoryRdfDataset("default",reference());
        var table=new EnrichedTable(new CsvConnector().automaticTable(path,1<<20,budget()),ref,plan(1<<20,8,4096));
        var registration=AutoCatalog.builder("urn:lake:","default").add(new SourceSpec("file",SourceSpec.Kind.CSV,path.toUri(),Map.of()),"rows",table).build();
        try(var session=registration.open(budget())){
            var engine=new EuphoryaEngine(session.rdf("default",ref),session.graph("default"));
            var rows=query(engine,QueryRequest.sparql("SELECT ?city ?state ?entity WHERE {?r <urn:lake:file/rows/column/city> ?city . ?r <urn:lake:file/rows/column/state> ?state . ?r <urn:lake:file/rows/column/state_entity> ?entity} ORDER BY ?city","urn:base:"));
            assertEquals(2,rows.size());assertTrue(rows.stream().allMatch(r->((Term.Literal)r.values().get("state")).lexical().equals("Texas")&&r.values().get("entity").equals(iri("TX"))));
            assertEquals(2,query(engine,QueryRequest.sparql("SELECT ?r WHERE {?r <urn:lake:file/rows/column/city_entity> ?entity . ?entity <urn:alias> 'ATX'@en}","urn:base:")).size());
            var cypher=query(engine,QueryRequest.cypher("MATCH (n:rows) RETURN n.city AS city,n.state AS state,n.city_status AS status","default"));
            assertEquals(4,cypher.size());assertEquals(2,cypher.stream().filter(r->text("Texas").equals(r.values().get("state"))).count());
            assertTrue(cypher.stream().anyMatch(r->text("Portland").equals(r.values().get("city"))&&text("AMBIGUOUS").equals(r.values().get("status"))&&r.values().get("state")==GraphValue.Null.INSTANCE));
            assertTrue(query(engine,QueryRequest.sparql("SELECT ?r WHERE {?r <urn:lake:file/rows/column/state> 'Oregon'}","urn:base:")).isEmpty());
        }
        assertArrayEquals(original,Files.readAllBytes(path));assertEquals(reference().size(),ref.size());
    }
    @Test void demandDrivenResolutionUsesPostingsAndCachesRepeatedValuesWithinBounds() throws Exception {
        var data=reference();for(int n=0;n<10000;n++)data.add(Quad.triple(iri("noise"+n),iri("label"),label("Other "+n)));
        var input=file("id,city\n1,Austin\n2,Austin\n3,ATX\n4,Portland\n5,Missing\n6,\\N\n7,urn:a\n");
        var table=new EnrichedTable(input,new MemoryRdfDataset("default",data),plan(1<<20,8,4096));
        try(var snapshot=table.open(budget())){
            var raw=new QueryMetrics();assertEquals(7,scan(snapshot,Set.of("city"),Map.of(),raw).size());assertEquals(0,raw.count(ENRICHMENT_REFERENCE_ROWS));assertEquals(0,snapshot.cacheRetainedBytes());
            var first=new QueryMetrics();var rows=scan(snapshot,table.schema().keySet(),Map.of(),first);
            assertEquals(7,rows.size());assertTrue(first.count(ENRICHMENT_REFERENCE_ROWS)<100);assertTrue(first.count(ENRICHMENT_CACHE_HITS)>0);
            assertTrue(snapshot.cacheRetainedBytes()>0&&snapshot.cacheRetainedBytes()<=1<<20);
            var second=new QueryMetrics();assertEquals(rows,scan(snapshot,table.schema().keySet(),Map.of(),second));assertEquals(0,second.count(ENRICHMENT_REFERENCE_ROWS));
            assertEquals(4,scan(snapshot,Set.of("city","state"),Map.of("state",text("Texas")),new QueryMetrics()).size());
            System.out.printf("semantic enrichment reference-quads=%d first-reference-rows=%d repeat-reference-rows=%d cache-bytes=%d%n",data.size(),first.count(ENRICHMENT_REFERENCE_ROWS),second.count(ENRICHMENT_REFERENCE_ROWS),snapshot.cacheRetainedBytes());
        }
    }
    @Test void noCacheAndTinyCacheKeepResultsExactAndFailuresReleaseScratch() throws Exception {
        var input=file("id,city\n1,Austin\n2,ATX\n3,Missing\n");var ref=new MemoryRdfDataset("default",reference());
        List<Map<String,GraphValue>> expected=null;
        for(long bytes:List.of(0L,700L,1L<<20)){
            var table=new EnrichedTable(input,ref,plan(bytes,8,4096));
            try(var snapshot=table.open(budget())){
                var metrics=new QueryMetrics();var rows=scan(snapshot,table.schema().keySet(),Map.of(),metrics);
                if(expected==null)expected=rows;else assertEquals(expected,rows);
                assertTrue(snapshot.cacheRetainedBytes()<=bytes);
                if(bytes==700)assertTrue(metrics.count(ENRICHMENT_CACHE_EVICTIONS)>0);
            }
        }
        var indirect=reference();indirect.remove(Quad.triple(iri("a"),iri("located"),iri("TX")));
        var boundedReference=new MemoryRdfDataset("default",indirect);
        for(var limited:List.of(plan(10000,1,4096),plan(10000,8,1))){
            var table=new EnrichedTable(input,boundedReference,limited);
            try(var snapshot=table.open(budget())){
                var metrics=new QueryMetrics();try(var cursor=snapshot.scan(Set.of("state"),Map.of(),budget(),metrics)){
                    assertThrows(IllegalStateException.class,cursor::hasNext);assertEquals(0,metrics.retainedBytes());
                    assertEquals(metrics.count(CURSORS_OPENED),metrics.count(CURSORS_CLOSED));
                }
            }
        }
    }
    @Test void graphScopeContextAndAmbiguousDerivedValuesNeverInventAState() throws Exception {
        var input=file("id,city\n1,Austin\n");var data=reference();
        data.addAll(List.of(Quad.triple(iri("foreign"),iri("label"),label("Austin")),Quad.triple(iri("foreign"),iri("type"),iri("City")),Quad.triple(iri("foreign"),iri("country"),iri("OtherCountry"))));
        var scoped=data.stream().map(q->new Quad(Optional.of(iri("reference")),q.subject(),q.predicate(),q.object())).toList();
        var combined=new ArrayList<>(scoped);combined.addAll(reference());
        var base=plan(1<<20,8,4096);
        var named=new EnrichmentPlan(base.column(),base.labels(),base.language(),Optional.of(iri("reference")),base.typePredicate(),base.subclassPredicate(),base.entityType(),base.constraints(),base.projections(),base.typeDepth(),base.maxVisited(),base.cacheBytes());
        try(var snapshot=new EnrichedTable(input,new MemoryRdfDataset("default",combined),named).open(budget())){
            assertEquals(text("Texas"),scan(snapshot,Set.of("state"),Map.of(),new QueryMetrics()).getFirst().get("state"));
        }
        data.addAll(List.of(Quad.triple(iri("a"),iri("located"),iri("OtherState")),Quad.triple(iri("OtherState"),iri("type"),iri("State"))));
        try(var snapshot=new EnrichedTable(input,new MemoryRdfDataset("default",data),base).open(budget())){
            var row=scan(snapshot,Set.of("city_status","state","state_status"),Map.of(),new QueryMetrics()).getFirst();
            assertEquals(text("MATCHED"),row.get("city_status"));assertEquals(text("AMBIGUOUS"),row.get("state_status"));assertEquals(GraphValue.Null.INSTANCE,row.get("state"));
        }
    }
    @Test void snapshotClosureCancellationAndMemoryFailureReleaseOpenCursors() throws Exception {
        var input=file("city\nAustin\nATX\n");var table=new EnrichedTable(input,new MemoryRdfDataset("default",reference()),plan(1<<20,8,4096));
        var metrics=new QueryMetrics();var snapshot=table.open(budget());var cursor=snapshot.scan(Set.of("state"),Map.of(),budget(),metrics);
        assertTrue(cursor.hasNext());snapshot.close();assertFalse(cursor.hasNext());assertEquals(0,metrics.retainedBytes());assertEquals(metrics.count(CURSORS_OPENED),metrics.count(CURSORS_CLOSED));
        var cancel=new java.util.concurrent.atomic.AtomicBoolean();var budget=new QueryBudget(8L<<20,0,Instant.now().plusSeconds(30),cancel::get);
        try(var view=table.open(budget)){
            var m=new QueryMetrics();try(var result=view.scan(Set.of("state"),Map.of(),budget,m)){
                assertTrue(result.hasNext());cancel.set(true);assertThrows(IllegalStateException.class,result::hasNext);
                assertEquals(0,m.retainedBytes());assertEquals(m.count(CURSORS_OPENED),m.count(CURSORS_CLOSED));
            }
        }
        try(var view=table.open(budget())){
            var m=new QueryMetrics();var tiny=new QueryBudget(512,0,Instant.now().plusSeconds(30),()->false);
            try(var result=view.scan(Set.of("state"),Map.of(),tiny,m)){
                assertThrows(IllegalStateException.class,result::hasNext);assertEquals(0,m.retainedBytes());assertEquals(m.count(CURSORS_OPENED),m.count(CURSORS_CLOSED));
            }
        }
    }
    @Test void jdbcAndParquetReceiveTheSameVirtualSchemaInBothQueryLanguages() throws Exception {
        String url="jdbc:h2:mem:"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1";
        try(var db=java.sql.DriverManager.getConnection(url);var sql=db.createStatement()){
            sql.execute("CREATE TABLE CITIES(ID VARCHAR PRIMARY KEY,CITY VARCHAR)");sql.execute("INSERT INTO CITIES VALUES('1','Austin')");
        }
        var path=dir.resolve("cities.parquet");
        var schema=org.apache.parquet.schema.MessageTypeParser.parseMessageType("message cities {required binary id (STRING);required binary city (STRING);}");
        var groups=new org.apache.parquet.example.data.simple.SimpleGroupFactory(schema);
        try(var writer=org.apache.parquet.hadoop.example.ExampleParquetWriter.builder(new org.apache.parquet.io.LocalOutputFile(path)).withType(schema).build()){
            writer.write(groups.newGroup().append("id","1").append("city","Austin"));
        }
        var readers=List.of(new io.euphorya.connectors.JdbcConnector().table(()->java.sql.DriverManager.getConnection(url),"CITIES"),
                io.euphorya.connectors.parquet.ParquetTableSource.discover(path,budget()));
        for(int i=0;i<readers.size();i++){
            var ref=new MemoryRdfDataset("default",reference());var enriched=new EnrichedTable(readers.get(i),ref,plan(1<<20,8,4096));
            var registration=AutoCatalog.builder("urn:lake:","default").add(new SourceSpec("source",i==0?SourceSpec.Kind.JDBC:SourceSpec.Kind.PARQUET,java.net.URI.create("urn:source"),Map.of()),"rows",enriched).build();
            try(var session=registration.open(budget())){
                var engine=new EuphoryaEngine(session.rdf("default",ref),session.graph("default"));
                var rdf=query(engine,QueryRequest.sparql("SELECT ?state WHERE {?r <urn:lake:source/rows/column/state> ?state}","urn:base:"));
                assertEquals("Texas",((Term.Literal)rdf.getFirst().values().get("state")).lexical());assertEquals(1,rdf.size());
                assertEquals(List.of(new QueryRow(Map.of("state",text("Texas")))),query(engine,QueryRequest.cypher("MATCH (n:rows) RETURN n.state AS state","default")));
            }
        }
    }
    @Test void materializedResultsTrackReferenceSnapshotsAndClosedSourceSessions() throws Exception {
        var input=file("id,city\n1,Austin\n");var original=reference();
        try(var cache=new MaterializedQueryCache()){
            for(String state:List.of("Texas","Changed")){
                var data=new ArrayList<>(original);data.removeIf(q->q.subject().equals(iri("TX"))&&q.predicate().equals(iri("label")));data.add(Quad.triple(iri("TX"),iri("label"),label(state)));
                var ref=new MemoryRdfDataset("default",data);var table=new EnrichedTable(input,ref,plan(1<<20,8,4096));
                var registration=AutoCatalog.builder("urn:lake:","default").add(new SourceSpec("file",SourceSpec.Kind.CSV,java.net.URI.create("urn:file"),Map.of()),"rows",table).build();
                try(var session=registration.open(budget())){
                    var engine=new EuphoryaEngine(session.rdf("default",ref));
                    try(var materialized=engine.materialize(QueryRequest.sparql("SELECT ?state WHERE {?r <urn:lake:file/rows/column/state> ?state}","urn:base:"),cache,budget())){
                        try(var result=materialized.lookup(Map.of(),budget())){assertEquals(state,((Term.Literal)result.next().values().get("state")).lexical());assertFalse(result.hasNext());}
                        session.close();assertThrows(IllegalStateException.class,()->materialized.lookup(Map.of(),budget()));
                    }
                }
            }
            assertEquals(2,cache.stats().builds());
        }
    }
}
