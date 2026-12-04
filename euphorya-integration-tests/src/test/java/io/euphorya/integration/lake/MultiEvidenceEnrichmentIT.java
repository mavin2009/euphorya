package io.euphorya.integration.lake;

import io.euphorya.connectors.*;
import io.euphorya.federation.*;
import io.euphorya.federation.enrichment.*;
import io.euphorya.model.*;
import io.euphorya.rdf.memory.MemoryRdfDataset;
import io.euphorya.source.*;
import io.euphorya.text.lucene.LuceneRdfIndex;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static io.euphorya.integration.lake.SemanticEnrichmentIT.*;
import static org.junit.jupiter.api.Assertions.*;

class MultiEvidenceEnrichmentIT {
    @TempDir Path dir;
    private EnrichmentPlan configuration(){
        var p=new Properties();p.setProperty("column","name");p.setProperty("entity.type","urn:Organization");
        p.setProperty("labels","urn:label");p.setProperty("type.predicate","urn:type");p.setProperty("projections","");
        p.setProperty("contexts","code,country,registration");
        for(String id:List.of("code","country","registration")){
            p.setProperty("context."+id+".column",id);p.setProperty("context."+id+".predicate","urn:"+id);
        }
        p.setProperty("context.code.match","exact");p.setProperty("context.registration.required","false");
        return EnrichmentPlan.from(p);
    }
    @Test void namedProjectionsCombineIndependentRelationshipEvidence() throws Exception {
        var p=new Properties();p.setProperty("column","name");p.setProperty("entity.type","urn:Organization");
        p.setProperty("labels","urn:label");p.setProperty("type.predicate","urn:type");
        p.setProperty("projections","country,parent");p.setProperty("contexts","market,division");
        for(String id:List.of("country","parent")){
            p.setProperty("projection."+id+".column","resolved_"+id);p.setProperty("projection."+id+".relation","urn:"+id);
            p.setProperty("projection."+id+".type","urn:Group");
        }
        p.setProperty("context.market.column","market");p.setProperty("context.market.projection","resolved_country");
        p.setProperty("context.market.predicate","urn:label");
        p.setProperty("context.division.column","division");p.setProperty("context.division.projection","resolved_parent");
        var data=new ArrayList<Quad>();
        for(String id:List.of("a","b")){
            data.add(Quad.triple(iri(id),iri("type"),iri("Organization")));data.add(Quad.triple(iri(id),iri("label"),label("Acme")));
            for(String relation:List.of("country","parent")){
                var target=iri(relation+id);data.add(Quad.triple(iri(id),iri(relation),target));data.add(Quad.triple(target,iri("type"),iri("Group")));
                data.add(Quad.triple(target,iri("label"),label(relation.equals("country")?(id.equals("a")?"US":"CA"):(id.equals("a")?"Global":"Regional"))));
            }
        }
        var csv=dir.resolve("groups.csv");Files.writeString(csv,"id,name,market,division\n1,ACME,us,GLOBAL\n2,Acme,US,Regional\n");
        try(var snapshot=new EnrichedTable(new CsvConnector().automaticTable(csv,1<<20,budget()),new MemoryRdfDataset("default",data),EnrichmentPlan.from(p)).open(budget())){
            var rows=scan(snapshot,Set.of("name_status","resolved_country","resolved_parent","resolved_parent_entity"),Map.of(),new QueryMetrics());
            assertEquals(text("MATCHED"),rows.getFirst().get("name_status"));assertEquals(text("US"),rows.getFirst().get("resolved_country"));
            assertEquals(text("Global"),rows.getFirst().get("resolved_parent"));assertEquals(text("urn:parenta"),rows.getFirst().get("resolved_parent_entity"));
            assertEquals(text("UNMATCHED"),rows.get(1).get("name_status"));assertEquals(GraphValue.Null.INSTANCE,rows.get(1).get("resolved_parent"));
        }
    }
    @Test void independentTypedEvidenceWorksAcrossCsvJdbcAndParquetWithoutDomainDictionaries() throws Exception {
        var data=new ArrayList<Quad>();
        for(String id:List.of("a","b"))data.addAll(List.of(Quad.triple(iri(id),iri("type"),iri("Organization")),
                Quad.triple(iri(id),iri("label"),label("Acme")),Quad.triple(iri(id),iri("code"),new Term.Literal("AbC",new Term.Iri("http://www.w3.org/2001/XMLSchema#string"),Optional.empty())),
                Quad.triple(iri(id),iri("country"),iri("US")),Quad.triple(iri(id),iri("registration"),new Term.Literal(id.equals("a")?"7":"8",new Term.Iri("http://www.w3.org/2001/XMLSchema#integer"),Optional.empty()))));
        var records=List.of(new String[]{"1","ACME","AbC","urn:US","7"},new String[]{"2","acme","AbC","urn:US","8"},
                new String[]{"3","Acme","AbC","urn:US",null},new String[]{"4","acme","abc","urn:US","7"},
                new String[]{"5","acme","AbC","urn:us","7"},new String[]{"6","acme","AbC",null,"7"},new String[]{"7","acme","AbC","urn:US","7"});
        var csv=dir.resolve("organizations.csv");var content=new StringBuilder("ID,NAME,CODE,COUNTRY,REGISTRATION\n");
        for(var row:records)content.append(String.join(",",Arrays.stream(row).map(v->v==null?"\\N":v).toList())).append('\n');Files.writeString(csv,content);
        String url="jdbc:h2:mem:"+UUID.randomUUID();
        try(var db=java.sql.DriverManager.getConnection(url)){
            try(var sql=db.createStatement()){sql.execute("CREATE TABLE ORGANIZATIONS(ID VARCHAR PRIMARY KEY, NAME VARCHAR, CODE VARCHAR, COUNTRY VARCHAR, REGISTRATION INTEGER)");}
            try(var insert=db.prepareStatement("INSERT INTO ORGANIZATIONS VALUES(?,?,?,?,?)")){
                for(var row:records){for(int i=0;i<4;i++)insert.setString(i+1,row[i]);if(row[4]==null)insert.setNull(5,java.sql.Types.INTEGER);else insert.setInt(5,Integer.parseInt(row[4]));insert.executeUpdate();}
            }
            var path=dir.resolve("organizations.parquet");
            var schema=org.apache.parquet.schema.MessageTypeParser.parseMessageType("message organizations {required binary ID (STRING);required binary NAME (STRING);required binary CODE (STRING);optional binary COUNTRY (STRING);optional int64 REGISTRATION;}");
            var groups=new org.apache.parquet.example.data.simple.SimpleGroupFactory(schema);
            try(var writer=org.apache.parquet.hadoop.example.ExampleParquetWriter.builder(new org.apache.parquet.io.LocalOutputFile(path)).withType(schema).build()){
                for(var row:records){var g=groups.newGroup().append("ID",row[0]).append("NAME",row[1]).append("CODE",row[2]);if(row[3]!=null)g.append("COUNTRY",row[3]);if(row[4]!=null)g.append("REGISTRATION",Long.parseLong(row[4]));writer.write(g);}
            }
            var sources=List.of(new CsvConnector().automaticTable(csv,1<<20,budget()),new JdbcConnector().table(()->java.sql.DriverManager.getConnection(url),"ORGANIZATIONS"),io.euphorya.connectors.parquet.ParquetTableSource.discover(path,budget()));
            var plan=configuration();
            try(var index=new LuceneRdfIndex(new MemoryRdfDataset("default",data),data,Set.copyOf(plan.labels()),LuceneRdfIndex.Limits.defaults(),budget())){
                for(var source:sources)try(var snapshot=new EnrichedTable(source,index,plan).open(budget())){
                    var metrics=new QueryMetrics();var rows=scan(snapshot,Set.of("ID","name_status","name_entity"),Map.of(),metrics);
                    var byId=new HashMap<String,Map<String,GraphValue>>();rows.forEach(r->byId.put(((GraphValue.Text)r.get("ID")).value(),r));
                    for(String id:List.of("1","2","7"))assertEquals(text("MATCHED"),byId.get(id).get("name_status"));
                    assertEquals(text("urn:a"),byId.get("1").get("name_entity"));assertEquals(text("urn:b"),byId.get("2").get("name_entity"));
                    assertEquals(text("AMBIGUOUS"),byId.get("3").get("name_status"));
                    for(String id:List.of("4","5"))assertEquals(text("UNMATCHED"),byId.get(id).get("name_status"));
                    assertEquals(text("MISSING_CONTEXT"),byId.get("6").get("name_status"));
                    var repeat=new QueryMetrics();assertEquals(rows,scan(snapshot,Set.of("ID","name_status","name_entity"),Map.of(),repeat));
                    assertEquals(0,repeat.count(QueryMetrics.Counter.TEXT_INDEX_LOOKUPS));assertEquals(0,metrics.count(QueryMetrics.Counter.TEXT_SCAN_ROWS));
                    assertTrue(snapshot.cacheRetainedBytes()<=plan.cacheBytes());
                }
            }
        }
    }
}
