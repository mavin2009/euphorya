package io.euphorya.integration.resolution;

import io.euphorya.algebra.*;
import io.euphorya.connectors.*;
import io.euphorya.connectors.parquet.ParquetTableSource;
import io.euphorya.federation.resolution.*;
import io.euphorya.model.*;
import io.euphorya.rdf.memory.MemoryRdfDataset;
import io.euphorya.source.*;
import io.euphorya.source.resolution.*;
import io.euphorya.text.lucene.resolution.LuceneEntityCandidates;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.jupiter.api.Assertions.*;
import static io.euphorya.source.QueryMetrics.Counter.*;

class ReconciliationSourcesIT {
    @TempDir Path dir;
    static Term.Iri iri(String s){return new Term.Iri("urn:fixture:"+s);}
    static Term.Literal text(String s){return new Term.Literal(s,new Term.Iri("http://www.w3.org/2001/XMLSchema#string"),Optional.empty());}
    static QueryBudget budget(){return new QueryBudget(16L<<20,0,Instant.now().plusSeconds(30),()->false);}
    static List<Quad> reference(){return List.of(Quad.triple(iri("known"),iri("type"),iri("Org")),Quad.triple(iri("known"),iri("label"),text("Example Health")),Quad.triple(iri("known"),iri("registration"),text("A01")));}
    static ReferenceProfiles.Mapping mapping(){return new ReferenceProfiles.Mapping(new GraphScope.Default(),iri("type"),iri("Org"),List.of(iri("label")),Map.of("registration",iri("registration")),Map.of());}
    @Test void repeatedPhysicalEvidenceCannotBeCountedAsTwoIndependentFields()throws Exception {
        var file=dir.resolve("duplicate-evidence.csv");Files.writeString(file,"id,name,city\n1,Example,North City\n");
        var table=new CsvConnector().table(file);
        try(var snapshot=table.open(budget())){
            var field=new TableMentions.Field("name","recipient",iri("Org"),Map.of(),Map.of("city","city","location","CITY"));
            assertThrows(IllegalArgumentException.class,()->TableMentions.open(snapshot,iri("source"),"id",List.of(field),budget(),new QueryMetrics()));
        }
        assertThrows(IllegalArgumentException.class,()->new ReferenceProfiles.Mapping(new GraphScope.Default(),iri("type"),iri("Org"),List.of(iri("label")),Map.of(),Map.of("city",iri("city"),"location",iri("city"))));
    }
    @Test void sourceIndependentMentionsResolveCsvJdbcAndParquetAgainstImportedRdf() throws Exception {
        var csv=dir.resolve("input.csv");String original="ID,RECIPIENT,PARENT,CODE\n1,Example Health,Example Hlth,A01\n2,EXAMPLE HEALTH LLC,Example Health,A01\n";Files.writeString(csv,original);
        var path=dir.resolve("input.parquet");var schema=org.apache.parquet.schema.MessageTypeParser.parseMessageType("message input {required binary ID (STRING);required binary RECIPIENT (STRING);required binary PARENT (STRING);required binary CODE (STRING);}");
        var groups=new org.apache.parquet.example.data.simple.SimpleGroupFactory(schema);
        try(var writer=org.apache.parquet.hadoop.example.ExampleParquetWriter.builder(new org.apache.parquet.io.LocalOutputFile(path)).withType(schema).build()){
            writer.write(groups.newGroup().append("ID","1").append("RECIPIENT","Example Health").append("PARENT","Example Hlth").append("CODE","A01"));
            writer.write(groups.newGroup().append("ID","2").append("RECIPIENT","EXAMPLE HEALTH LLC").append("PARENT","Example Health").append("CODE","A01"));
        }
        String url="jdbc:h2:mem:"+UUID.randomUUID();
        try(var db=DriverManager.getConnection(url)){
            try(var s=db.createStatement()){s.execute("CREATE TABLE INPUT(ID VARCHAR PRIMARY KEY, RECIPIENT VARCHAR, PARENT VARCHAR, CODE VARCHAR)");s.execute("INSERT INTO INPUT VALUES('1','Example Health','Example Hlth','A01'),('2','EXAMPLE HEALTH LLC','Example Health','A01')");}
            var sources=List.of(new CsvConnector().automaticTable(csv,1<<20,budget()),new JdbcConnector().table(()->DriverManager.getConnection(url),"INPUT"),ParquetTableSource.discover(path,budget()));
            var fields=List.of(new TableMentions.Field("recipient","recipient",iri("Org"),Map.of("registration","code"),Map.of()),new TableMentions.Field("parent","parent recipient",iri("Org"),Map.of("registration","code"),Map.of()));
            for(var source:sources){
                var metrics=new QueryMetrics();var reference=ReferenceProfiles.read(new MemoryRdfDataset("default",reference()),mapping(),100,budget(),metrics);
                try(var snapshot=source.open(budget());var mentions=TableMentions.open(snapshot,iri("source"),"id",fields,budget(),metrics)){
                    var result=new EntityReconciler(ReconciliationPolicy.defaults(iri("new:")),(p,b)->new LuceneEntityCandidates(p,1L<<20,b)).reconcile(()->mentions,reference,budget());
                    assertEquals(4,result.stats().linkedExisting());assertEquals(1,result.entities().size());assertEquals(iri("known"),result.entities().getFirst().id());
                    assertEquals(4,result.decisions().stream().map(d->d.mention().id()).distinct().count());
                }
                assertEquals(metrics.count(CURSORS_OPENED),metrics.count(CURSORS_CLOSED));
            }
            try(var s=db.createStatement();var rows=s.executeQuery("SELECT COUNT(*) FROM INPUT")){rows.next();assertEquals(2,rows.getInt(1));}
        }
        assertEquals(original,Files.readString(csv));
    }
    @Test void referenceGenerationChangesInvalidateTheWholeProposedResult(){
        var changed=new AtomicBoolean();var original=new MemoryRdfDataset("default",reference());
        var data=new RdfDataset(){
            public String name(){return "default";}public String version(){return "v";}
            public Optional<DataVersion> dataVersion(List<LogicalPlan.Match> patterns){return Optional.of(DataVersion.snapshot(changed.get()?"new":"old"));}
            public ScanSource source(LogicalPlan.Match pattern){return original.source(pattern);}
        };
        var snapshot=ReferenceProfiles.read(data,mapping(),100,budget(),new QueryMetrics());
        var mention=new EntityMention(iri("mention"),iri("source"),"v1","row1","recipient","Example",new EntityProfile(iri("Org"),Set.of("Example"),Map.of("registration","A01"),Map.of(),Optional.empty()));
        var reconciler=new EntityReconciler(ReconciliationPolicy.defaults(iri("new:")),(p,b)->{var index=new LuceneEntityCandidates(p,1L<<20,b);changed.set(true);return index;});
        assertThrows(IllegalStateException.class,()->reconciler.reconcile(List.of(mention),snapshot,budget()));
    }
    @Test void exportedEvidenceCanSeedTheNextReconciliationBatch(){
        var profile=new EntityProfile(iri("Org"),Set.of("Example Health"),Map.of("registry","001"),Map.of(),Optional.empty());
        var mention=new EntityMention(iri("mention"),iri("source"),"v1","row1","provider","Example Health",profile);
        var reconciler=new EntityReconciler(ReconciliationPolicy.defaults(iri("new:")),(p,b)->new LuceneEntityCandidates(p,1L<<20,b));
        var first=reconciler.reconcile(List.of(mention),List.of(),budget());
        var quads=new ArrayList<Quad>();first.quads().forEach(quads::add);
        var mapping=new ReferenceProfiles.Mapping(new GraphScope.Default(),new Term.Iri("http://www.w3.org/1999/02/22-rdf-syntax-ns#type"),iri("Org"),List.of(new Term.Iri("http://www.w3.org/2004/02/skos/core#altLabel")),Map.of("registry",ReconciliationResult.evidencePredicate("identifier","registry")),Map.of());
        var refs=ReferenceProfiles.read(new MemoryRdfDataset("default",quads),mapping,100,budget(),new QueryMetrics());
        var next=reconciler.reconcile(List.of(new EntityMention(iri("later"),iri("source"),"v2","row2","recipient","Example Hlth",new EntityProfile(iri("Org"),Set.of("Example Hlth"),profile.identifiers(),Map.of(),Optional.empty()))),refs,budget());
        assertEquals(first.entities().getFirst().id(),next.entities().getFirst().id());assertEquals(ReconciliationResult.Status.LINKED_EXISTING,next.decisions().getFirst().status());
    }
}
