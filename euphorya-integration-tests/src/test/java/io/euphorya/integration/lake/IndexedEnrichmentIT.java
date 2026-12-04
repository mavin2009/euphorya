package io.euphorya.integration.lake;

import io.euphorya.algebra.*;
import io.euphorya.engine.*;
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
import static io.euphorya.source.QueryMetrics.Counter.*;
import static org.junit.jupiter.api.Assertions.*;

class IndexedEnrichmentIT {
    @TempDir Path dir;
    @Test void entityIrisKeepTheirCaseEvenWhenLabelsAreFolded() throws Exception {
        var data=reference();data.addAll(List.of(Quad.triple(iri("A"),iri("type"),iri("City")),Quad.triple(iri("A"),iri("country"),iri("US")),Quad.triple(iri("A"),iri("located"),iri("OR"))));
        var base=plan(1<<20,8,4096);var folded=new EnrichmentPlan(base.column(),base.labels(),base.language(),base.referenceGraph(),base.typePredicate(),base.subclassPredicate(),base.entityType(),base.constraints(),base.projections(),8,4096,1<<20,true,List.of());
        var csv=dir.resolve("iris.csv");Files.writeString(csv,"id,city\n1,urn:a\n2,urn:A\n");
        try(var index=new LuceneRdfIndex(new MemoryRdfDataset("default",data),data,Set.copyOf(base.labels()),LuceneRdfIndex.Limits.defaults(),budget());
            var view=new EnrichedTable(new io.euphorya.connectors.CsvConnector().automaticTable(csv,1<<20,budget()),index,folded).open(budget())){
            assertEquals(List.of(Map.of("state",text("Texas")),Map.of("state",text("Oregon"))),scan(view,Set.of("state"),Map.of(),new QueryMetrics()));
        }
    }
    @Test void changedReferenceDataCannotServeStalePostings(){
        var data=reference();var memory=new MemoryRdfDataset("default",data);var revision=new java.util.concurrent.atomic.AtomicInteger();
        var source=new RdfDataset(){
            public String name(){return "default";}public String version(){return "fixed";}
            public Optional<DataVersion> dataVersion(List<LogicalPlan.Match> patterns){return Optional.of(DataVersion.snapshot(Integer.toString(revision.get())));}
            public ScanSource source(LogicalPlan.Match pattern){return memory.source(pattern);}
        };
        try(var index=new LuceneRdfIndex(source,data,Set.of(iri("label")),LuceneRdfIndex.Limits.defaults(),budget())){
            var scan=index.textSource(new TextMatch(Optional.empty(),iri("label"),"AUSTIN","en",true));revision.incrementAndGet();
            assertThrows(IllegalStateException.class,()->scan.open(Map.of(),budget(),new QueryMetrics()));
        }
    }
    @Test void normalizedPostingsUseRowContextAndNeverScanTheReferenceForEachValue() throws Exception {
        var data=reference();data.addAll(List.of(Quad.triple(iri("p2"),iri("located"),iri("CA")),Quad.triple(iri("CA"),iri("type"),iri("State")),Quad.triple(iri("CA"),iri("label"),label("California"))));
        for(int i=0;i<10000;i++)data.add(Quad.triple(iri("noise"+i),iri("label"),label("Other "+i)));
        var ref=new MemoryRdfDataset("default",data);var base=plan(1<<20,8,4096);
        var plan=new EnrichmentPlan(base.column(),base.labels(),base.language(),base.referenceGraph(),base.typePredicate(),base.subclassPredicate(),base.entityType(),base.constraints(),base.projections(),8,4096,1<<20,true,
                List.of(new EnrichmentPlan.Context("region","state",Optional.empty(),"")));
        var csv=dir.resolve("input.csv");Files.writeString(csv,"id,city,region\n1,PORTLAND,OREGON\n2,portland,California\n3,ＡＵＳＴＩＮ,TEXAS\n4,ATX,Texas\n5,Portland,\\N\n6,Portland,Unknown\n7,Portland,Oregon\n");
        var original=Files.readAllBytes(csv);
        try(var index=new LuceneRdfIndex(ref,data,Set.copyOf(plan.labels()),LuceneRdfIndex.Limits.defaults(),budget())){
            var table=new EnrichedTable(new io.euphorya.connectors.CsvConnector().automaticTable(csv,1<<20,budget()),index,plan);
            try(var view=table.open(budget())){
                var first=new QueryMetrics();var rows=scan(view,Set.of("id","state","city_entity","city_status"),Map.of(),first);
                var states=new HashMap<String,GraphValue>();rows.forEach(r->states.put(((GraphValue.Text)r.get("id")).value(),r.get("state")));
                assertEquals(text("Oregon"),states.get("1"));assertEquals(text("California"),states.get("2"));assertEquals(text("Texas"),states.get("3"));
                assertEquals(GraphValue.Null.INSTANCE,states.get("5"));assertEquals(GraphValue.Null.INSTANCE,states.get("6"));
                assertTrue(rows.stream().anyMatch(r->text("MISSING_CONTEXT").equals(r.get("city_status"))));
                assertEquals(0,first.count(TEXT_SCAN_ROWS));assertTrue(first.count(TEXT_INDEX_CANDIDATES)<=12);assertTrue(first.count(TEXT_INDEX_LOOKUPS)>0);
                System.out.printf("indexed_enrichment documents=%d disk_bytes=%d candidates=%d reference_scan_rows=%d%n",index.stats().documents(),index.stats().diskBytes(),first.count(TEXT_INDEX_CANDIDATES),first.count(TEXT_SCAN_ROWS));
                var repeat=new QueryMetrics();assertEquals(rows,scan(view,Set.of("id","state","city_entity","city_status"),Map.of(),repeat));assertEquals(0,repeat.count(TEXT_INDEX_LOOKUPS));
            }
            var registration=AutoCatalog.builder("urn:lake:","default").add(new SourceSpec("file",SourceSpec.Kind.CSV,csv.toUri(),Map.of()),"rows",table).build();
            try(var session=registration.open(budget())){
                var engine=new EuphoryaEngine(session.rdf("default",index),session.graph("default"));
                assertEquals(5,query(engine,QueryRequest.sparql("SELECT ?city ?state WHERE {?r <urn:lake:file/rows/column/city_entity> ?city . ?r <urn:lake:file/rows/column/state> ?state}","urn:base:")).size());
                assertEquals(7,query(engine,QueryRequest.cypher("MATCH (n:rows) RETURN n.city,n.state,n.city_status","default")).size());
            }
            var noContext=new EnrichmentPlan(base.column(),base.labels(),base.language(),base.referenceGraph(),base.typePredicate(),base.subclassPredicate(),base.entityType(),base.constraints(),base.projections(),8,4096,1<<20,true,List.of());
            try(var view=new EnrichedTable(new io.euphorya.connectors.CsvConnector().automaticTable(csv,1<<20,budget()),index,noContext).open(budget())){
                assertEquals(text("AMBIGUOUS"),scan(view,Set.of("city_status"),Map.of("id",text("1")),new QueryMetrics()).getFirst().get("city_status"));
            }
        }
        assertArrayEquals(original,Files.readAllBytes(csv));
    }
    @Test void indexedLabelsRespectGraphsLanguagesExactModeAndClosedLifetimes(){
        var data=List.of(Quad.triple(iri("a"),iri("label"),label("München")),
                new Quad(Optional.of(iri("g")),iri("b"),iri("label"),label("MÜNCHEN")),
                Quad.triple(iri("c"),iri("alias"),label("MÜNCHEN")));
        var index=new LuceneRdfIndex(new MemoryRdfDataset("default",data),data,Set.of(iri("label")),LuceneRdfIndex.Limits.defaults(),budget());
        for(var graph:List.of(Optional.<Term.Iri>empty(),Optional.of(iri("g")))){
            var source=index.textSource(new TextMatch(graph,iri("label"),"mu\u0308nchen","en",true));
            assertEquals(1,source.statistics().estimatedRows());
            try(var rows=source.open(Map.of(),budget(),new QueryMetrics())){assertEquals(graph.isEmpty()?iri("a"):iri("b"),rows.next().values().get("entity"));assertFalse(rows.hasNext());}
        }
        for(var match:List.of(new TextMatch(Optional.empty(),iri("label"),"MÜNCHEN","fr",true),new TextMatch(Optional.empty(),iri("label"),"MÜNCHEN","en",false))){
            try(var rows=index.textSource(match).open(Map.of(),budget(),new QueryMetrics())){assertFalse(rows.hasNext());}
        }
        var fallback=new QueryMetrics();try(var rows=index.textSource(new TextMatch(Optional.empty(),iri("alias"),"münchen","en",true)).open(Map.of(),budget(),fallback)){
            assertEquals(iri("c"),rows.next().values().get("entity"));assertFalse(rows.hasNext());assertEquals(1,fallback.count(TEXT_SCAN_ROWS));
        }
        index.close();index.close();assertThrows(IllegalStateException.class,()->index.textSource(new TextMatch(Optional.empty(),iri("label"),"München","en",true)));
        assertThrows(IllegalStateException.class,()->new LuceneRdfIndex(new MemoryRdfDataset("default",data),data,Set.of(iri("label")),new LuceneRdfIndex.Limits(1,1),budget()));
    }
}
