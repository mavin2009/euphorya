package io.euphorya.integration.lake;

import io.euphorya.algebra.QueryRequest;
import io.euphorya.connectors.parquet.ParquetTableSource;
import io.euphorya.engine.EuphoryaEngine;
import io.euphorya.federation.*;
import io.euphorya.model.*;
import io.euphorya.planner.Explain;
import io.euphorya.rdf.memory.MemoryRdfDataset;
import io.euphorya.source.*;
import org.apache.parquet.hadoop.example.ExampleParquetWriter;
import org.apache.parquet.hadoop.metadata.CompressionCodecName;
import org.apache.parquet.example.data.simple.SimpleGroupFactory;
import org.apache.parquet.io.LocalOutputFile;
import org.apache.parquet.schema.MessageTypeParser;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static io.euphorya.source.QueryMetrics.Counter.*;
import static io.euphorya.integration.lake.FederatedQueryIT.budget;

class AdaptiveLakeIT {
    @TempDir Path dir;
    static final String NS="urn:auto:";
    record Result(List<QueryRow> rows,QueryMetrics metrics) {}
    static Result query(EuphoryaEngine engine,QueryRequest request) {
        try(var execution=engine.query(request,budget())) {
            var rows=new ArrayList<QueryRow>();execution.forEachRemaining(rows::add);
            assertEquals(0,execution.metrics().retainedBytes());assertEquals(execution.metrics().count(CURSORS_OPENED),execution.metrics().count(CURSORS_CLOSED));
            return new Result(rows,execution.metrics());
        }
    }
    Path csv() throws Exception {
        var path=dir.resolve("rows.csv");var text=new StringBuilder("id,age,active,name\n");
        for(int i=0;i<1000;i++)text.append(i).append(',').append(i%100).append(',').append(i%2==0).append(",Person").append(i).append('\n');
        Files.writeString(path,text);return path;
    }
    AutoCatalog.Registration register(Path path,TableFiles.Discovered source) {
        return AutoCatalog.builder(NS,"g").add(new SourceSpec("file",source.kind(),path.toUri(),Map.of()),"rows",source.table()).build();
    }
    @Test void oneCallDiscoveryInfersTypesAndLearnsNewIndexesFromSparqlDemand() throws Exception {
        var path=csv();var original=Files.readAllBytes(path);var source=TableFiles.discover(path,2L<<20,budget());
        assertThrows(UnsupportedOperationException.class,()->TableFiles.discover(dir.resolve("unknown.xyz"),1L<<20,budget()));
        assertEquals(SourceSpec.Kind.CSV,source.kind());assertEquals(1000,source.table().discoveryRows());
        try(var session=register(path,source).open(budget())) {
            var engine=new EuphoryaEngine(session.rdf("default",null),session.graph("g"));
            assertTrue(session.indexes().values().stream().allMatch(i->i.distinctValues().isEmpty()));
            var request=QueryRequest.sparql("SELECT ?s WHERE {?s <urn:auto:file/rows/column/age> \"42\"^^<http://www.w3.org/2001/XMLSchema#long>}",NS);
            engine.prepare(request,budget());assertTrue(session.indexes().values().stream().allMatch(i->i.buildRows()==0));
            var cold=query(engine,request);var warm=query(engine,request);
            assertEquals(cold.rows(),warm.rows());assertEquals(10,warm.rows().size());
            assertEquals(1000,cold.metrics().count(TABLE_ROWS));assertEquals(10,warm.metrics().count(TABLE_ROWS));
            assertEquals(1,cold.metrics().count(SOURCE_INDEX_PUBLICATIONS));assertEquals(0,warm.metrics().count(SOURCE_INDEX_BUILD_ROWS));
            for(String literal:List.of("\"042\"^^<http://www.w3.org/2001/XMLSchema#long>","42","\"42\"@en")) {
                var absent=query(engine,QueryRequest.sparql("SELECT ?s WHERE {?s <urn:auto:file/rows/column/age> "+literal+"}",NS));
                assertTrue(absent.rows().isEmpty());assertEquals(0,absent.metrics().count(TABLE_SCANS));
            }
            var flag=query(engine,QueryRequest.sparql("SELECT ?s WHERE {?s <urn:auto:file/rows/column/active> true}",NS));assertEquals(500,flag.rows().size());
            assertEquals(Set.of("age","active"),session.indexes().values().iterator().next().distinctValues().keySet());
            var graph=query(engine,QueryRequest.cypher("MATCH (n:rows) RETURN n.age AS age, n.active AS active","g"));
            assertEquals(1000,graph.rows().size());assertInstanceOf(GraphValue.Integer.class,graph.rows().getFirst().values().get("age"));
            assertInstanceOf(GraphValue.Bool.class,graph.rows().getFirst().values().get("active"));
            System.out.printf("adaptive_csv discovery=1000 cold_rows=%d warm_rows=%d built_columns=%s%n",cold.metrics().count(TABLE_ROWS),warm.metrics().count(TABLE_ROWS),session.indexes().values().iterator().next().distinctValues().keySet());
        }
        assertArrayEquals(original,Files.readAllBytes(path));try(var files=Files.list(dir)){assertEquals(1,files.count());}
    }
    @Test void plannerChargesLazyBuildOnceAndJoinsLearnAnIdentityIndex() throws Exception {
        var path=csv();var source=TableFiles.discover(path,2L<<20,budget());var nativeRows=new ArrayList<Quad>();
        for(int i=0;i<10;i++)nativeRows.add(Quad.triple(AutoCatalog.rowIri(NS,"file","rows",List.of(new GraphValue.Text(""+i))),new Term.Iri("urn:chosen"),new Term.Iri("urn:yes")));
        try(var session=register(path,source).open(budget())) {
            var engine=new EuphoryaEngine(session.rdf("default",new MemoryRdfDataset("default",nativeRows)));
            var request=QueryRequest.sparql("SELECT ?s ?age WHERE {?s <urn:chosen> <urn:yes> . ?s <urn:auto:file/rows/column/age> ?age}",NS);
            var plan=Explain.text(engine.prepare(request,budget()).plan().root());assertTrue(plan.contains("INDEX_NESTED_LOOP"),plan);assertTrue(plan.contains("lookupSetup=1000.0"),plan);
            var cold=query(engine,request);var warm=query(engine,request);assertEquals(new HashSet<>(cold.rows()),new HashSet<>(warm.rows()));assertEquals(10,warm.rows().size());
            assertEquals(1009,cold.metrics().count(TABLE_ROWS));assertEquals(10,warm.metrics().count(TABLE_ROWS));assertEquals(Set.of("id"),session.indexes().values().iterator().next().distinctValues().keySet());
        }
    }
    @Test void cypherEndpointProbesBuildAndReuseTheSameAdaptiveSourceIndexes() throws Exception {
        var people=csv();var orders=dir.resolve("orders.csv");var data=new StringBuilder("id,person_id\n");
        for(int i=0;i<10;i++)data.append(i).append(',').append(i).append('\n');Files.writeString(orders,data);
        var p=TableFiles.discover(people,2L<<20,budget()).table();var o=TableFiles.discover(orders,2L<<20,budget()).table();
        var spec=new SourceSpec("file",SourceSpec.Kind.CSV,dir.toUri(),Map.of());
        var registration=AutoCatalog.builder(NS,"g").add(spec,"people",p)
                .add(spec,"orders",o,o.primaryKey(),List.of(new TableSource.ForeignKey("customer",List.of("person_id"),"people",List.of("id")))).build();
        try(var session=registration.open(budget())) {
            var engine=new EuphoryaEngine(session.rdf("default",null),session.graph("g"));
            var request=QueryRequest.cypher("MATCH (o:orders)-[r:customer]->(p:people) RETURN p.name AS name","g");
            var cold=query(engine,request);var warm=query(engine,request);
            assertEquals(cold.rows(),warm.rows());assertEquals(10,warm.rows().size());
            assertTrue(cold.metrics().count(SOURCE_INDEX_PUBLICATIONS)>0);
            assertEquals(0,warm.metrics().count(SOURCE_INDEX_BUILD_ROWS));
            assertTrue(warm.metrics().count(TABLE_ROWS)<cold.metrics().count(TABLE_ROWS)/5);
            assertTrue(session.indexes().get(new FederatedSession.Table("file","people")).distinctValues().containsKey("id"));
            System.out.printf("adaptive_cypher cold_rows=%d warm_rows=%d build_rows=%d%n",cold.metrics().count(TABLE_ROWS),warm.metrics().count(TABLE_ROWS),cold.metrics().count(SOURCE_INDEX_BUILD_ROWS));
        }
    }
    @Test void parquetFooterDiscoveryAndPruningWorkThroughBothGraphLanguages() throws Exception {
        var path=dir.resolve("rows.parquet");var schema=MessageTypeParser.parseMessageType("message rows { required int64 id; required binary name (STRING); required binary payload (STRING); }");
        var factory=new SimpleGroupFactory(schema);
        try(var writer=ExampleParquetWriter.builder(new LocalOutputFile(path)).withType(schema).withCompressionCodec(CompressionCodecName.UNCOMPRESSED)
                .withDictionaryEncoding(false).withRowGroupSize(4096).withMinRowCountForPageSizeCheck(1).withMaxRowCountForPageSizeCheck(5).build()) {
            for(int i=0;i<50;i++)writer.write(factory.newGroup().append("id",(long)i).append("name","Person"+i).append("payload","p".repeat(1000)));
        }
        var source=TableFiles.discover(path,1L<<20,budget());assertEquals(SourceSpec.Kind.PARQUET,source.kind());
        assertEquals(0,source.table().discoveryRows());assertTrue(((ParquetTableSource)source.table()).discoveryBytes()>0);
        try(var session=register(path,source).open(budget())) {
            var engine=new EuphoryaEngine(session.rdf("default",null),session.graph("g"));
            var id=AutoCatalog.rowIri(NS,"file","rows",List.of(new GraphValue.Integer(23)));
            var rdf=query(engine,QueryRequest.sparql("SELECT ?name WHERE {<"+id.value()+"> <urn:auto:file/rows/column/name> ?name}",NS));
            assertEquals(1,rdf.rows().size());assertEquals("Person23",((Term.Literal)rdf.rows().getFirst().values().get("name")).lexical());
            assertTrue(rdf.metrics().count(ROW_GROUPS_SKIPPED)>0);assertTrue(rdf.metrics().count(TABLE_ROWS)<50);
            var graph=query(engine,QueryRequest.cypher("MATCH (n:rows) RETURN n.name AS name","g"));assertEquals(50,graph.rows().size());
            assertTrue(graph.rows().stream().anyMatch(r->r.values().get("name").equals(new GraphValue.Text("Person23"))));
            var zero=query(engine,QueryRequest.sparql("SELECT ?s WHERE {?s ?p ?o} LIMIT 0",NS));assertEquals(0,zero.metrics().count(SOURCE_BYTES));
        }
        try(var files=Files.list(dir)){assertEquals(1,files.count());}
    }
}
