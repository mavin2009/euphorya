package io.euphorya.cli.command;

import io.euphorya.algebra.QueryRequest;
import io.euphorya.connectors.CsvConnector;
import io.euphorya.engine.*;
import io.euphorya.federation.AutoCatalog;
import io.euphorya.model.*;
import io.euphorya.rdf.memory.MemoryRdfDataset;
import io.euphorya.source.*;
import org.apache.commons.csv.CSVFormat;
import org.junit.jupiter.api.Test;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import static io.euphorya.source.QueryMetrics.Counter.EXAMINED;
import static org.junit.jupiter.api.Assertions.*;

class MaterializedRealDataTest {
    private static QueryBudget budget(){return new QueryBudget(64L<<20,0,Instant.now().plusSeconds(60),()->false);}
    private static Term.Iri iri(String value){return new Term.Iri(value);}
    private static Term.Literal text(String value){return new Term.Literal(value,iri("http://www.w3.org/2001/XMLSchema#string"),Optional.empty());}
    @Test void joinsRealUsgsEventsToNativeNetworkDataAndReusesBothLanguageResults() throws Exception {
        var file=Path.of(Objects.requireNonNull(getClass().getResource("/usgs/earthquakes-2024-01-01.csv")).toURI());
        var expected=new LinkedHashMap<String,Map<String,String>>();
        try(var reader=Files.newBufferedReader(file);var parser=CSVFormat.DEFAULT.builder().setHeader().setSkipHeaderRecord(true).get().parse(reader)) {
            parser.forEach(row->expected.put(row.get("id"),row.toMap()));
        }
        assertEquals(471,expected.size());var networks=new HashSet<String>();expected.values().forEach(row->networks.add(row.get("net")));assertEquals(13,networks.size());
        var nativeTriples=new ArrayList<Quad>();
        for(var code:networks)nativeTriples.add(Quad.triple(iri("urn:network:"+code),iri("urn:networkCode"),text(code)));
        var nativeData=new MemoryRdfDataset("default",nativeTriples);
        var registration=AutoCatalog.builder("urn:lake:","default").add(new SourceSpec("events",SourceSpec.Kind.CSV,file.toUri(),Map.of()),"rows",new CsvConnector().automaticTable(file,2L<<20,budget())).build();
        var sparql=QueryRequest.sparql("SELECT ?id ?place ?network WHERE {?e <urn:lake:events/rows/column/id> ?id . ?e <urn:lake:events/rows/column/place> ?place . ?e <urn:lake:events/rows/column/net> ?code . ?network <urn:networkCode> ?code}","urn:lake:");
        var cypher=QueryRequest.cypher("MATCH (e:rows) RETURN e.id AS id, e.place AS place, e.net AS network","default");
        try(var session=registration.open(budget());var cache=new MaterializedQueryCache()) {
            var engine=new EuphoryaEngine(session.rdf("default",nativeData),session.graph("default"));
            try(var rdf=engine.materialize(sparql,cache,budget());var graph=engine.materialize(cypher,cache,budget())) {
                assertEquals(471,rdf.rowCount());assertEquals(471,graph.rowCount());var ids=List.copyOf(expected.keySet());
                for(int i=0;i<1000;i++) {
                    String id=ids.get(i%ids.size());var row=expected.get(id);
                    try(var matches=rdf.lookup(Map.of("id",text(id)),budget())) {
                        var actual=matches.next();assertEquals(text(row.get("place")),actual.get("place").orElseThrow());assertEquals(iri("urn:network:"+row.get("net")),actual.get("network").orElseThrow());assertFalse(matches.hasNext());assertEquals(1,matches.metrics().count(EXAMINED));
                    }
                    try(var matches=graph.lookup(Map.of("id",new GraphValue.Text(id)),budget())) {
                        var actual=matches.next();assertEquals(new GraphValue.Text(row.get("place")),actual.get("place").orElseThrow());assertEquals(new GraphValue.Text(row.get("net")),actual.get("network").orElseThrow());assertFalse(matches.hasNext());assertEquals(1,matches.metrics().count(EXAMINED));
                    }
                }
                try(var reused=engine.materialize(sparql,cache,budget());var reusedGraph=engine.materialize(cypher,cache,budget())) {assertEquals(471,reused.rowCount());assertEquals(471,reusedGraph.rowCount());}
                assertEquals(2,cache.stats().builds());assertEquals(2,cache.stats().hits());assertEquals(2,cache.stats().indexBuilds());assertEquals(2000,cache.stats().examinedRows());
                assertTrue(cache.stats().retainedBytes()<2L<<20);
                System.out.printf("materialized_usgs events=471 networks=13 languages=2 lookups=2000 builds=%d index_builds=%d candidates=%d retained_bytes=%d%n",cache.stats().builds(),cache.stats().indexBuilds(),cache.stats().examinedRows(),cache.stats().retainedBytes());
            }
        }
    }
}
