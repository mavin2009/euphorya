package io.euphorya.engine;
import io.euphorya.engine.internal.compile.SelectCompiler;

import io.euphorya.algebra.*;
import io.euphorya.model.*;
import io.euphorya.planner.*;
import io.euphorya.rdf.memory.MemoryRdfDataset;
import io.euphorya.source.*;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static io.euphorya.source.QueryMetrics.Counter.*;

class ProjectionPushdownTest {
    private static Term.Iri iri(String value) { return new Term.Iri("urn:"+value); }
    private static QueryBudget budget(long bytes) { return new QueryBudget(bytes,0,Instant.now().plusSeconds(30),()->false); }
    private static PlannerOptions options(long bytes,boolean enabled) { return new PlannerOptions(bytes,10,100_000,false,false,false,enabled); }
    private static QueryRequest query(String text) { return QueryRequest.sparql(text,"urn:base:"); }
    private static Map<QueryRow,Long> bag(PreparedSelect plan,long bytes) {
        var result=new HashMap<QueryRow,Long>();
        try(var execution=plan.execute(budget(bytes))) {
            execution.forEachRemaining(row->result.merge(row,1L,Long::sum));
            assertEquals(0,execution.metrics().retainedBytes());
            assertEquals(execution.metrics().count(CURSORS_OPENED),execution.metrics().count(CURSORS_CLOSED));
        }
        return result;
    }
    @Test void wideUnusedTermsLeaveJoinStateAndSmallBudgetQueryCompletes() {
        var data=new ArrayList<Quad>();
        for(int i=0;i<128;i++) for(String p:List.of("p","q")) data.add(Quad.triple(iri("s"+i),iri(p),
                new Term.Literal("x".repeat(4096)+p+i,iri("text"),Optional.empty())));
        var engine=new EuphoryaEngine(new MemoryRdfDataset("default",data));
        var request=query("SELECT ?s WHERE {?s <urn:p> ?unused . ?s <urn:q> ?other}");
        long ample=4L<<20;
        var baseline=engine.prepare(request,options(ample,false),budget(ample));
        var pruned=engine.prepare(request,options(ample,true),budget(ample));
        assertNotSame(baseline,pruned); assertSame(pruned,engine.prepare(request,options(ample,true),budget(ample)));
        assertEquals(bag(baseline,ample),bag(pruned,ample));
        assertEquals(128,bag(pruned,ample).size());
        long baselinePeak;
        try(var execution=baseline.execute(budget(ample))) {
            execution.forEachRemaining(row->{}); baselinePeak=execution.metrics().peakBytes();
            assertEquals(512,execution.metrics().count(SCAN_VALUES));
        }
        try(var execution=pruned.execute(budget(ample))) {
            execution.forEachRemaining(row->{});
            assertEquals(256,execution.metrics().count(SCAN_VALUES));
            assertTrue(execution.metrics().peakBytes()*10<baselinePeak);
        }
        long small=128L<<10;
        assertEquals(128,bag(engine.prepare(request,options(small,true),budget(small)),small).size());
        try(var execution=engine.prepare(request,options(small,false),budget(small)).execute(budget(small))) {
            assertThrows(IllegalStateException.class,()->execution.forEachRemaining(row->{}));
            assertEquals(0,execution.metrics().retainedBytes());
            assertEquals(execution.metrics().count(CURSORS_OPENED),execution.metrics().count(CURSORS_CLOSED));
        }
    }
    @Test void hiddenCrossPatternKeysCannotBeDropped() {
        var data=List.of(Quad.triple(iri("a"),iri("p"),iri("x")),Quad.triple(iri("a"),iri("q"),iri("y")),
                Quad.triple(iri("b"),iri("p"),iri("x")),Quad.triple(iri("b"),iri("q"),iri("x")));
        var engine=new EuphoryaEngine(new MemoryRdfDataset("default",data));
        var plan=engine.prepare(query("SELECT ?s WHERE {?s <urn:p> ?hidden . ?s <urn:q> ?hidden}"),budget(1L<<20));
        assertTrue(plan.sources().values().stream().allMatch(s->s.variables().contains("hidden")));
        assertEquals(Map.of(new QueryRow(Map.of("s",iri("b"))),1L),bag(plan,1L<<20));
    }
    @Test void zeroColumnScansKeepCartesianMultiplicityAndUnboundProjection() {
        var data=List.of(Quad.triple(iri("a"),iri("p"),iri("x")),Quad.triple(iri("a"),iri("p"),iri("y")),
                Quad.triple(iri("b"),iri("q"),iri("x")),Quad.triple(iri("b"),iri("q"),iri("y")),Quad.triple(iri("b"),iri("q"),iri("z")));
        var engine=new EuphoryaEngine(new MemoryRdfDataset("default",data));
        var plan=engine.prepare(query("SELECT ?absent WHERE {?s <urn:p> ?x . ?t <urn:q> ?y}"),budget(1L<<20));
        assertTrue(plan.sources().values().stream().allMatch(s->s.variables().isEmpty()));
        assertEquals(Map.of(new QueryRow(Map.of()),6L),bag(plan,1L<<20));
    }
    @Test void distinctBeforeProjectionIsABarrier() {
        var data=new MemoryRdfDataset("default",List.of(Quad.triple(iri("a"),iri("p"),iri("x")),Quad.triple(iri("a"),iri("p"),iri("y"))));
        var match=new LogicalPlan.Match(new GraphScope.Default(),new Slot.Variable("s"),new Slot.Constant(iri("p")),new Slot.Variable("hidden"));
        var parsed=new ParsedQuery(QueryLanguage.SPARQL_11,"default",new LogicalPlan.Project(new LogicalPlan.Distinct(match),List.of("s")));
        var plan=new SelectCompiler().compile(parsed,data,options(1L<<20,true),budget(1L<<20));
        assertTrue(plan.sources().values().iterator().next().variables().contains("hidden"));
        assertEquals(Map.of(new QueryRow(Map.of("s",iri("a"))),2L),bag(plan,1L<<20));
    }
    @Test void seededProjectedBagsMatchNaiveOracleWithPushdownOnAndOff() {
        var random=new Random(552901);
        for(int trial=0;trial<25;trial++) {
            var data=new LinkedHashSet<Quad>();
            for(int i=0;i<60;i++) data.add(Quad.triple(iri("s"+random.nextInt(7)),iri(random.nextBoolean()?"p":"q"),iri("v"+random.nextInt(9))));
            var expected=new HashMap<QueryRow,Long>();
            for(var a:data) for(var b:data)
                if(a.predicate().equals(iri("p"))&&b.predicate().equals(iri("q"))&&a.subject().equals(b.subject()))
                    expected.merge(new QueryRow(Map.of("s",a.subject())),1L,Long::sum);
            var engine=new EuphoryaEngine(new MemoryRdfDataset("default",data));
            for(boolean enabled:new boolean[]{false,true}) assertEquals(expected,bag(engine.prepare(
                    query("SELECT ?s WHERE {?s <urn:p> ?hidden . ?s <urn:q> ?other}"),options(1L<<20,enabled),budget(1L<<20)),1L<<20));
        }
    }
}
