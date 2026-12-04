package io.euphorya.engine;

import io.euphorya.algebra.*;
import io.euphorya.model.*;
import io.euphorya.planner.*;
import io.euphorya.rdf.memory.MemoryRdfDataset;
import io.euphorya.source.*;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class SelectExecutionTest {
    private static Term.Iri iri(String s){return new Term.Iri("urn:"+s);}
    private static QueryBudget budget(){return new QueryBudget(1L<<20,0,Instant.now().plusSeconds(30),()->false);}
    private static QueryRequest request(String text){return QueryRequest.sparql(text,"urn:base:");}
    private static EuphoryaEngine engine() {
        var a=Quad.triple(iri("a"),iri("name"),iri("shared"));
        return new EuphoryaEngine(new MemoryRdfDataset("default",List.of(a,a,
                Quad.triple(iri("b"),iri("name"),iri("shared")),Quad.triple(iri("a"),iri("status"),iri("active")))));
    }
    private static List<QueryRow> results(EuphoryaEngine engine,String query) {
        try(var execution=engine.query(request(query),budget())) {
            var results=new ArrayList<QueryRow>(); execution.forEachRemaining(results::add); return results;
        }
    }
    @Test void fullSelectPathJoinsProjectsAndKeepsBagsUntilDistinct() {
        var engine=engine();
        assertEquals(1,results(engine,"SELECT ?s WHERE { ?s <urn:name> ?n . ?s <urn:status> <urn:active> }").size());
        assertEquals(2,results(engine,"SELECT ?n WHERE { ?s <urn:name> ?n }").size());
        assertEquals(1,results(engine,"SELECT DISTINCT ?n WHERE { ?s <urn:name> ?n }").size());
        assertEquals(1,results(engine,"SELECT ?n WHERE { ?s <urn:name> ?n } LIMIT 1 OFFSET 1").size());
        assertTrue(results(engine,"SELECT ?n WHERE { ?s <urn:missing> ?n }").isEmpty());
    }
    @Test void emptyPatternIsOneEmptyBindingAndLimitZeroDoesNotScan() {
        var engine=engine();
        assertEquals(List.of(new QueryRow(Map.of())),results(engine,"SELECT ?absent WHERE {}"));
        try(var execution=engine.query(request("SELECT ?s WHERE {?s ?p ?o} LIMIT 0"),budget())) {
            assertFalse(execution.hasNext()); assertEquals(0,execution.metrics().count(QueryMetrics.Counter.EXAMINED));
        }
    }
    @Test void preparedCacheSeparatesBudgetsAndSnapshotsAndExecutionsHaveIndependentState() {
        var engine=engine();var request=request("SELECT ?s WHERE {?s <urn:name> ?o}");
        var first=engine.prepare(request,budget()); assertSame(first,engine.prepare(request,budget()));
        assertEquals(1,engine.cacheStats().hits());
        var smaller=new QueryBudget(1024,0,Instant.now().plusSeconds(30),()->false);
        assertNotSame(first,engine.prepare(request,smaller));
        try(var a=first.execute(budget());var b=first.execute(budget())) {
            a.next(); assertEquals(0,b.metrics().count(QueryMetrics.Counter.RESULT_ROWS));
        }
        var other=new EuphoryaEngine(new MemoryRdfDataset("default",List.of()));
        assertNotEquals(first.snapshotVersion(),other.prepare(request,budget()).snapshotVersion());
        assertTrue(results(other,request.text()).isEmpty());
    }
    @Test void preparedCacheEvictsAtItsBound() {
        var engine=engine();
        for(int i=0;i<130;i++) engine.prepare(request("SELECT ?s WHERE {?s <urn:name> ?o} # "+i),budget());
        assertEquals(128,engine.cacheStats().entries()); assertEquals(130,engine.cacheStats().misses());
    }
    @Test void selectiveBindingAvoidsFullRepeatedScansAndPrepareDoesNotConsumeRows() {
        var quads=new ArrayList<Quad>();
        for(int i=0;i<2000;i++) quads.add(Quad.triple(iri("s"+i),iri("name"),iri("n"+i)));
        quads.add(Quad.triple(iri("s0"),iri("status"),iri("active")));
        var engine=new EuphoryaEngine(new MemoryRdfDataset("default",quads));
        var request=request("SELECT ?s ?n WHERE {?s <urn:name> ?n . ?s <urn:status> <urn:active>}");
        var prepared=engine.prepare(request,budget());
        assertTrue(Explain.text(prepared.plan().root()).contains("INDEX_NESTED_LOOP"));
        try(var execution=prepared.execute(budget())) {
            assertEquals(0,execution.metrics().count(QueryMetrics.Counter.EXAMINED));
            assertEquals(iri("s0"),execution.next().values().get("s")); assertFalse(execution.hasNext());
            assertTrue(execution.metrics().count(QueryMetrics.Counter.EXAMINED)<10);
        }
    }
    @Test void rdfExecutionCannotAccidentallyFlattenCypherOrSubqueryScopes() {
        var engine=engine();
        assertThrows(UnsupportedOperationException.class,()->engine.query(QueryRequest.cypher("MATCH (n) RETURN n","default"),budget()));
        assertThrows(IllegalArgumentException.class,()->engine.query(new QueryRequest(QueryLanguage.SPARQL_11,"SELECT * WHERE {?s ?p ?o}","unknown",Optional.empty()),budget()));
        // The subquery selects b before the outer join; flattening the slice would incorrectly return a.
        assertTrue(results(engine,"SELECT ?s WHERE { {SELECT ?s WHERE {?s <urn:name> ?n} ORDER BY DESC(?s) LIMIT 1} ?s <urn:status> ?t }").isEmpty());
    }
    @Test void optimizedAndNonIndexedPlansMatchIndependentBagOracleOnSeededData() {
        var random=new Random(82421);
        for(int trial=0;trial<20;trial++) {
            var input=new LinkedHashSet<Quad>();
            for(int i=0;i<80;i++) input.add(Quad.triple(iri("s"+random.nextInt(8)),iri(random.nextBoolean()?"p":"q"),iri("o"+random.nextInt(6))));
            var expected=new HashMap<QueryRow,Long>();
            for(var a:input) for(var b:input)
                if(a.predicate().equals(iri("p"))&&b.predicate().equals(iri("q"))&&a.subject().equals(b.subject()))
                    expected.merge(new QueryRow(Map.of("o",a.object())),1L,Long::sum);
            var engine=new EuphoryaEngine(new MemoryRdfDataset("default",input));
            var query=request("SELECT ?o WHERE { ?s <urn:p> ?o . ?s <urn:q> ?v }");
            for(boolean indexed:new boolean[]{true,false}) {
                var prepared=engine.prepare(query,new PlannerOptions(1L<<20,10,100_000,indexed),budget());
                var actual=new HashMap<QueryRow,Long>();
                try(var execution=prepared.execute(budget())) { execution.forEachRemaining(r->actual.merge(r,1L,Long::sum)); }
                assertEquals(expected,actual,"trial "+trial+" indexed="+indexed);
            }
        }
    }
    @Test void repeatedKeysSelectMemoPlanAndReuseLookupsAcrossIndependentExecutions() {
        var quads=new ArrayList<Quad>();
        for(int i=0;i<2000;i++) quads.add(Quad.triple(iri("c"+i),iri("name"),iri("n"+i)));
        var expected=new HashMap<QueryRow,Long>();
        for(int i=0;i<1000;i++) {
            quads.add(Quad.triple(iri("e"+i),iri("customer"),iri("c"+(i%10))));
            expected.merge(new QueryRow(Map.of("n",iri("n"+(i%10)))),1L,Long::sum);
        }
        var engine=new EuphoryaEngine(new MemoryRdfDataset("default",quads));
        var query=request("SELECT ?n WHERE {?e <urn:customer> ?c . ?c <urn:name> ?n}");
        for(boolean memo:new boolean[]{false,true}) {
            var prepared=engine.prepare(query,new PlannerOptions(1L<<20,10,100_000,true,memo),budget());
            assertEquals(memo,Explain.text(prepared.plan().root()).contains("MEMOIZED_INDEX_NESTED_LOOP"));
            for(int run=0;run<2;run++) try(var execution=prepared.execute(budget())) {
                var actual=new HashMap<QueryRow,Long>(); execution.forEachRemaining(r->actual.merge(r,1L,Long::sum));
                assertEquals(expected,actual);
                assertEquals(memo?10:1000,execution.metrics().count(QueryMetrics.Counter.LOOKUPS));
                assertEquals(memo?1010:2000,execution.metrics().count(QueryMetrics.Counter.EXAMINED));
                assertEquals(memo?990:0,execution.metrics().count(QueryMetrics.Counter.MEMO_HITS));
                assertEquals(0,execution.metrics().retainedBytes());
            }
        }
    }
}
