package io.euphorya.engine;

import io.euphorya.algebra.QueryRequest;
import io.euphorya.model.*;
import io.euphorya.rdf.memory.MemoryRdfDataset;
import io.euphorya.source.QueryBudget;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ValuesPlanningTest {
    private static Term.Iri iri(String value){return new Term.Iri("urn:"+value);}
    private static QueryBudget budget(){return new QueryBudget(1L<<20,0,Instant.now().plusSeconds(30),()->false);}
    @Test void valuesPositionDoesNotFragmentJoinSearchOrLoseDuplicateAndUnboundRows(){
        var data=new ArrayList<Quad>();
        for(String id:List.of("a","b")){
            data.add(Quad.triple(iri(id),iri("state"),iri(id.equals("a")?"one":"two")));
            data.add(Quad.triple(iri(id),iri("value"),iri("value-"+id)));
            data.add(Quad.triple(iri(id),iri("label"),iri("label-"+id)));
        }
        var engine=new EuphoryaEngine(new MemoryRdfDataset("default",data));
        String values="VALUES ?state {<urn:one> <urn:one> UNDEF} ";
        String first="?s <urn:state> ?state . ",rest="?s <urn:value> ?v . ?s <urn:label> ?l . ";
        for(String body:List.of(values+first+rest,first+values+rest,first+rest+values)){
            var prepared=engine.prepare(QueryRequest.sparql("SELECT ?s ?state ?v WHERE {"+body+"}","urn:base:"),budget());
            assertTrue(prepared.planning().candidates()>0,"VALUES must leave the connected BGP available to join search");
            var counts=new HashMap<QueryValue,Integer>();
            try(var rows=prepared.execute(budget())){
                while(rows.hasNext())counts.merge(rows.next().values().get("s"),1,Integer::sum);
                assertEquals(0,rows.metrics().retainedBytes());
            }
            assertEquals(Map.of(iri("a"),3,iri("b"),1),counts);
        }
    }
}
