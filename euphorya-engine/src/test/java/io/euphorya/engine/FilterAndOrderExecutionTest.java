package io.euphorya.engine;

import io.euphorya.algebra.*;
import io.euphorya.model.*;
import io.euphorya.planner.*;
import io.euphorya.rdf.memory.MemoryRdfDataset;
import io.euphorya.source.*;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.jupiter.api.Assertions.*;
import static io.euphorya.source.QueryMetrics.Counter.*;

class FilterAndOrderExecutionTest {
    private static Term.Iri iri(String s){return new Term.Iri("urn:"+s);}
    private static Term number(int n){return new Term.Literal(Integer.toString(n),new Term.Iri("http://www.w3.org/2001/XMLSchema#integer"),Optional.empty());}
    private static QueryBudget budget(long memory){return new QueryBudget(memory,0,Instant.now().plusSeconds(30),()->false);}
    private static QueryRequest request(String s){return QueryRequest.sparql(s,"urn:base:");}
    private static EuphoryaEngine engine(int count){
        var rows=new ArrayList<Quad>();
        for(int n=count-1;n>=0;n--){rows.add(Quad.triple(iri("s"+n),iri("p"),number(n)));rows.add(Quad.triple(iri("s"+n),iri("q"),iri("v"+n)));}
        return new EuphoryaEngine(new MemoryRdfDataset("default",rows));
    }
    private record Run(List<QueryRow> rows,QueryMetrics metrics){}
    private static Run run(PreparedSelect plan,long bytes){
        try(var execution=plan.execute(budget(bytes))){
            var rows=new ArrayList<QueryRow>();execution.forEachRemaining(rows::add);
            assertEquals(0,execution.metrics().retainedBytes());
            assertEquals(execution.metrics().count(CURSORS_OPENED),execution.metrics().count(CURSORS_CLOSED));
            return new Run(rows,execution.metrics());
        }
    }
    @Test void exactTermFilterUsesPostingsBeforeJoin(){
        var engine=engine(10000);long memory=32L<<20;
        var query=request("SELECT ?s ?n ?v WHERE {?s <urn:p> ?n . ?s <urn:q> ?v FILTER(sameTerm(?s,<urn:s42>))}");
        var off=new PlannerOptions(memory,10,100000,true,true,true,true,true,false);
        var on=new PlannerOptions(memory,10,100000,true,true,true,true,true,true);
        var baseline=run(engine.prepare(query,off,budget(memory)),memory);
        var pushed=run(engine.prepare(query,on,budget(memory)),memory);
        assertEquals(baseline.rows(),pushed.rows());assertEquals(1,pushed.rows().size());
        assertEquals(2,pushed.metrics().count(EXAMINED));
        assertTrue(baseline.metrics().count(EXAMINED)>=10000);
        System.out.printf("filter exact baseline=%d pushed=%d examined%n",baseline.metrics().count(EXAMINED),pushed.metrics().count(EXAMINED));
    }
    @Test void valueFilterReducesHashJoinCandidatesWithoutChangingNumericEquality(){
        var engine=engine(10000);long memory=32L<<20;
        var query=request("SELECT ?s ?n ?v WHERE {?s <urn:p> ?n . ?s <urn:q> ?v FILTER(?n<10)}");
        var off=new PlannerOptions(memory,10,100000,false,false,false,false,false,false);
        var on=new PlannerOptions(memory,10,100000,false,false,false,false,false,true);
        var baseline=run(engine.prepare(query,off,budget(memory)),memory);
        var pushed=run(engine.prepare(query,on,budget(memory)),memory);
        assertEquals(new HashSet<>(baseline.rows()),new HashSet<>(pushed.rows()));assertEquals(10,pushed.rows().size());
        assertEquals(10000,baseline.metrics().count(JOIN_CANDIDATES));assertEquals(10,pushed.metrics().count(JOIN_CANDIDATES));
        System.out.printf("filter residual baseline=%d pushed=%d join candidates%n",baseline.metrics().count(JOIN_CANDIDATES),pushed.metrics().count(JOIN_CANDIDATES));
    }
    @Test void orderWithLimitAndOffsetKeepsSmallStateAndCorrectOrder(){
        var engine=engine(10000);long memory=64L<<10;
        var query=request("SELECT ?s ?n WHERE {?s <urn:p> ?n} ORDER BY ?n LIMIT 10 OFFSET 5");
        var plan=engine.prepare(query,budget(memory));var result=run(plan,memory);
        assertEquals(10,result.rows().size());
        for(int i=0;i<10;i++)assertEquals(number(i+5),result.rows().get(i).values().get("n"));
        assertEquals(10000,result.metrics().count(SORT_INPUT_ROWS));assertTrue(result.metrics().peakBytes()<32L<<10);
        System.out.printf("order top-k input=%d peak-accounted-bytes=%d%n",result.metrics().count(SORT_INPUT_ROWS),result.metrics().peakBytes());
        try(var execution=engine.prepare(request("SELECT ?s ?n WHERE {?s <urn:p> ?n} ORDER BY ?n"),budget(memory)).execute(budget(memory))){
            assertThrows(IllegalStateException.class,()->execution.forEachRemaining(row->{}));
            assertEquals(0,execution.metrics().retainedBytes());
            assertEquals(execution.metrics().count(CURSORS_OPENED),execution.metrics().count(CURSORS_CLOSED));
        }
    }
    @Test void fullyBoundSubqueryJoinUsesHashRatherThanRepeatedScans(){
        var engine=engine(1000);long memory=4L<<20;
        var query=request("SELECT ?s ?n ?v WHERE {{SELECT ?s ?n WHERE {?s <urn:p> ?n}} {SELECT ?s ?v WHERE {?s <urn:q> ?v}}}");
        var plan=engine.prepare(query,budget(memory));
        assertEquals(PhysicalPlan.Algorithm.HASH,assertInstanceOf(PhysicalPlan.Join.class,plan.plan().root()).algorithm());
        var result=run(plan,memory);assertEquals(1000,result.rows().size());
        assertEquals(2000,result.metrics().count(EXAMINED));assertEquals(1000,result.metrics().count(JOIN_CANDIDATES));
        System.out.printf("subquery join examined=%d candidates=%d%n",result.metrics().count(EXAMINED),result.metrics().count(JOIN_CANDIDATES));
    }
    @Test void zeroLimitAndCancellationReleaseSortState(){
        var engine=engine(100);long memory=1L<<20;
        var zero=run(engine.prepare(request("SELECT ?n WHERE {?s <urn:p> ?n} ORDER BY ?n LIMIT 0"),budget(memory)),memory);
        assertTrue(zero.rows().isEmpty());assertEquals(0,zero.metrics().count(EXAMINED));
        var cancelled=new AtomicBoolean();var budget=new QueryBudget(memory,0,Instant.now().plusSeconds(30),cancelled::get);
        var prepared=engine.prepare(request("SELECT ?n WHERE {?s <urn:p> ?n} ORDER BY ?n"),budget);
        try(var execution=prepared.execute(budget)){
            assertTrue(execution.hasNext());cancelled.set(true);
            assertThrows(IllegalStateException.class,execution::hasNext);
            assertEquals(0,execution.metrics().retainedBytes());
            assertEquals(execution.metrics().count(CURSORS_OPENED),execution.metrics().count(CURSORS_CLOSED));
        }
    }
}
