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
import static io.euphorya.source.QueryMetrics.Counter.*;

class OptionalQueryTest {
    static Term.Iri iri(String s){return new Term.Iri("urn:"+s);}
    static QueryBudget budget(){return new QueryBudget(16L<<20,0,Instant.now().plusSeconds(30),()->false);}
    static QueryRequest request(String s){return QueryRequest.sparql(s,"urn:base:");}
    @Test void indexedOptionalReducesWorkWithoutDroppingMissingMatches() {
        var quads=new ArrayList<Quad>();
        for(int i=0;i<2000;i++)quads.add(Quad.triple(iri("s"+i),iri("name"),iri("n"+i)));
        for(int i=0;i<10;i++)quads.add(Quad.triple(iri("s"+i),iri("active"),iri("yes")));
        quads.add(Quad.triple(iri("absent"),iri("active"),iri("yes")));
        var engine=new EuphoryaEngine(new MemoryRdfDataset("default",quads));
        var query=request("SELECT ?s ?n WHERE {?s <urn:active> <urn:yes> OPTIONAL {?s <urn:name> ?n}}");
        var expected=new HashSet<QueryRow>();
        for(int i=0;i<10;i++)expected.add(new QueryRow(Map.of("s",iri("s"+i),"n",iri("n"+i))));
        expected.add(new QueryRow(Map.of("s",iri("absent"))));
        for(boolean indexed:new boolean[]{false,true}) {
            var prepared=engine.prepare(query,new PlannerOptions(16L<<20,10,100000,indexed),budget());
            var join=assertInstanceOf(PhysicalPlan.CompatibilityJoin.class,prepared.plan().root());
            assertEquals(indexed,join.indexed()); assertTrue(join.optional());
            assertEquals(Set.of("s"),join.definitelyBoundVariables());
            assertTrue(Explain.text(join).contains("LEFT_COMPATIBILITY_JOIN"));
            try(var execution=prepared.execute(budget())) {
                assertEquals(0,execution.metrics().count(EXAMINED));
                var rows=new ArrayList<QueryRow>();execution.forEachRemaining(rows::add);
                assertEquals(11,rows.size());assertEquals(expected,new HashSet<>(rows));
                assertEquals(indexed?21:22011,execution.metrics().count(EXAMINED));
                assertEquals(indexed?11:0,execution.metrics().count(LOOKUPS));
                assertEquals(0,execution.metrics().retainedBytes());
                assertEquals(execution.metrics().count(CURSORS_OPENED),execution.metrics().count(CURSORS_CLOSED));
                System.out.printf("optional indexed=%s examined=%d lookups=%d%n",indexed,execution.metrics().count(EXAMINED),execution.metrics().count(LOOKUPS));
            }
        }
    }
    @Test void nestedOptionalRightSideIsIndependentOfOuterBindings() {
        // A lateral rewrite would retain b=urn:b here, which is incorrect: the independent
        // inner OPTIONAL binds a=urn:other and is incompatible with the outer a=urn:a.
        var engine=new EuphoryaEngine(new MemoryRdfDataset("default",List.of(
                Quad.triple(iri("a"),iri("p"),iri("x")),
                Quad.triple(iri("b"),iri("q"),iri("y")),
                Quad.triple(iri("other"),iri("r"),iri("b")))));
        var query=request("SELECT ?a ?b WHERE {?a <urn:p> <urn:x> OPTIONAL {?b <urn:q> <urn:y> OPTIONAL {?a <urn:r> ?b}}}");
        for(boolean indexed:new boolean[]{false,true}) {
            var prepared=engine.prepare(query,new PlannerOptions(16L<<20,10,100000,indexed),budget());
            try(var execution=prepared.execute(budget())) {
                assertEquals(new QueryRow(Map.of("a",iri("a"))),execution.next());assertFalse(execution.hasNext());
                assertEquals(0,execution.metrics().retainedBytes());
            }
        }
    }
    @Test void optionalEmptyBranchesAndDistinctKeepTheirSemantics() {
        var engine=new EuphoryaEngine(new MemoryRdfDataset("default",List.of()));
        for(String query:List.of("SELECT * WHERE {OPTIONAL {?s <urn:p> ?o}}",
                "SELECT * WHERE {OPTIONAL {} OPTIONAL {?s <urn:p> ?o}}"))
            try(var execution=engine.query(request(query),budget())) {
                assertEquals(new QueryRow(Map.of()),execution.next());assertFalse(execution.hasNext());
            }
        try(var execution=engine.query(request("SELECT * WHERE {?s <urn:p> ?o OPTIONAL {}}"),budget())) {assertFalse(execution.hasNext());}
    }
    @Test void optionalCannotBypassGlobalPatternLimitOrReadBeforeValidation() {
        RdfDataset unreadable=new RdfDataset() {
            public String name(){return "default";}public String version(){return "test";}
            public ScanSource source(LogicalPlan.Match match){throw new AssertionError("Source resolved before validation");}
        };
        var query=new StringBuilder("SELECT * WHERE {?s <urn:p> ?o ");
        for(int i=0;i<256;i++)query.append("OPTIONAL {?s <urn:q"+i+"> ?v"+i+"} ");
        query.append('}');
        assertThrows(IllegalArgumentException.class,()->new EuphoryaEngine(unreadable).prepare(request(query.toString()),budget()));
    }
}
