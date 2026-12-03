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

class DistinctExecutionTest {
    private static Term.Iri iri(String value) { return new Term.Iri("urn:"+value); }
    private static QueryBudget budget() { return new QueryBudget(4L<<20,0,Instant.now().plusSeconds(30),()->false); }
    private static PlannerOptions options(boolean enabled) { return new PlannerOptions(4L<<20,10,100_000,true,true,enabled); }
    private static QueryRequest request(String query) { return QueryRequest.sparql(query,"urn:base:"); }
    private static Map<QueryRow,Long> bag(PreparedSelect plan) {
        var bag=new HashMap<QueryRow,Long>();
        try(var execution=plan.execute(budget())) {
            execution.forEachRemaining(row->bag.merge(row,1L,Long::sum));
            assertEquals(0,execution.metrics().retainedBytes());
            assertEquals(execution.metrics().count(CURSORS_OPENED),execution.metrics().count(CURSORS_CLOSED));
        }
        return bag;
    }
    private static MemoryRdfDataset fixture() {
        var data=new ArrayList<Quad>();
        for(int i=0;i<120;i++) {
            data.add(Quad.triple(iri("s"+i),iri("name"),iri("n"+(i%5))));
            if(i<100) for(int j=0;j<20;j++) data.add(Quad.triple(iri("s"+i),iri("tag"),iri("t"+j)));
        }
        return new MemoryRdfDataset("default",data);
    }
    @Test void distinctExistenceAvoidsFanoutAndCacheSeparatesRewriteOptions() {
        var engine=new EuphoryaEngine(fixture());
        var query=request("SELECT DISTINCT ?s ?name WHERE {?s <urn:name> ?name . ?s <urn:tag> ?tag}");
        var baseline=engine.prepare(query,options(false),budget());
        var optimized=engine.prepare(query,options(true),budget());
        assertNotSame(baseline,optimized);
        assertSame(optimized,engine.prepare(query,options(true),budget()));
        assertEquals(PhysicalPlan.Algorithm.INDEX_SEMI_JOIN,((PhysicalPlan.Join)optimized.plan().root()).algorithm());
        var expected=new HashMap<QueryRow,Long>();
        for(int i=0;i<100;i++) expected.put(new QueryRow(Map.of("s",iri("s"+i),"name",iri("n"+(i%5)))),1L);
        assertEquals(expected,bag(baseline)); assertEquals(expected,bag(optimized));
        try(var execution=optimized.execute(budget())) {
            execution.forEachRemaining(row->{});
            assertEquals(220,execution.metrics().count(EXAMINED));
            assertEquals(100,execution.metrics().count(SEMI_MATCHES));
            assertEquals(120,execution.metrics().count(LOOKUPS));
        }
        var projected=request("SELECT DISTINCT ?name WHERE {?s <urn:name> ?name . ?s <urn:tag> ?tag}");
        assertEquals(5,bag(engine.prepare(projected,options(true),budget())).size());
        assertEquals(bag(engine.prepare(projected,options(false),budget())),bag(engine.prepare(projected,options(true),budget())));
    }
    @Test void ordinarySelectAndVisibleInnerVariablesKeepBagSemantics() {
        var engine=new EuphoryaEngine(fixture());
        for(String text:List.of("SELECT ?s WHERE {?s <urn:name> ?name . ?s <urn:tag> ?tag}",
                "SELECT DISTINCT ?name ?tag WHERE {?s <urn:name> ?name . ?s <urn:tag> ?tag}")) {
            var plan=engine.prepare(request(text),options(true),budget());
            assertNotEquals(PhysicalPlan.Algorithm.INDEX_SEMI_JOIN,((PhysicalPlan.Join)plan.plan().root()).algorithm());
            assertEquals(bag(engine.prepare(request(text),options(false),budget())),bag(plan));
            if(!text.contains("DISTINCT")) assertEquals(2000,bag(plan).values().stream().mapToLong(Long::longValue).sum());
        }
    }
    @Test void sliceBeforeDistinctIsABarrierWhileOuterSliceRetainsStages() {
        var data=fixture(); var engine=new EuphoryaEngine(data);
        var parsed=engine.parse(request("SELECT ?s ?name WHERE {?s <urn:name> ?name . ?s <urn:tag> ?tag}"));
        var barrier=new ParsedQuery(QueryLanguage.SPARQL_11,"default",new LogicalPlan.Distinct(new LogicalPlan.Slice(parsed.plan(),0,5)));
        var plan=new SelectCompiler().compile(barrier,data,options(true),budget());
        assertNotEquals(PhysicalPlan.Algorithm.INDEX_SEMI_JOIN,((PhysicalPlan.Join)plan.plan().root()).algorithm());
        assertEquals(bag(new SelectCompiler().compile(barrier,data,options(false),budget())),bag(plan));
        var limited=engine.prepare(request("SELECT DISTINCT ?s ?name WHERE {?s <urn:name> ?name . ?s <urn:tag> ?tag} LIMIT 1 OFFSET 2"),budget());
        assertEquals(PhysicalPlan.Algorithm.INDEX_SEMI_JOIN,((PhysicalPlan.Join)limited.plan().root()).algorithm());
        assertEquals(1,bag(limited).size()); // Without ORDER BY the chosen subset is not promised.
        var zero=engine.prepare(request("SELECT DISTINCT ?s WHERE {?s <urn:name> ?name . ?s <urn:tag> ?tag} LIMIT 0"),budget());
        try(var execution=zero.execute(budget())) { assertFalse(execution.hasNext()); assertEquals(0,execution.metrics().count(CURSORS_OPENED)); }
    }
    @Test void seededDistinctPlansMatchIndependentOracleIncludingEmptyAndDuplicateProjections() {
        var random=new Random(99182);
        for(int trial=0;trial<30;trial++) {
            var input=new LinkedHashSet<Quad>();
            for(int i=0;i<20;i++) {
                input.add(Quad.triple(iri("s"+i),iri("name"),iri("n"+random.nextInt(4))));
                for(int j=0;j<random.nextInt(15);j++) input.add(Quad.triple(iri("s"+i),iri("tag"),iri("t"+j)));
            }
            if(trial==0) input.removeIf(q->q.predicate().equals(iri("tag")));
            var expected=new HashMap<QueryRow,Long>();
            for(var a:input) for(var b:input)
                if(a.predicate().equals(iri("name"))&&b.predicate().equals(iri("tag"))&&a.subject().equals(b.subject()))
                    expected.put(new QueryRow(Map.of("name",a.object())),1L);
            var engine=new EuphoryaEngine(new MemoryRdfDataset("default",input));
            for(boolean enabled:new boolean[]{false,true})
                assertEquals(expected,bag(engine.prepare(request("SELECT DISTINCT ?name WHERE {?s <urn:name> ?name . ?s <urn:tag> ?tag}"),options(enabled),budget())),"trial="+trial);
        }
    }
}
