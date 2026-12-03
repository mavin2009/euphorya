package io.euphorya.rdf.memory;

import io.euphorya.algebra.*;
import io.euphorya.model.*;
import io.euphorya.source.*;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class MemoryRdfDatasetTest {
    private static Term.Iri iri(String s){return new Term.Iri("urn:"+s);}
    private static Slot var(String s){return new Slot.Variable(s);}
    private static QueryBudget budget(){return new QueryBudget(1L<<20,0,Instant.now().plusSeconds(10),()->false);}
    @Test void repeatedVariablesAndRdfSetSemanticsSurviveIndexScans() {
        var self=Quad.triple(iri("a"),iri("p"),iri("a"));
        var data=new MemoryRdfDataset("default",List.of(self,self,Quad.triple(iri("a"),iri("p"),iri("b"))));
        assertEquals(2,data.size());
        var source=data.source(new LogicalPlan.Match(new GraphScope.Default(),var("x"),new Slot.Constant(iri("p")),var("x")));
        try(var cursor=source.open(Map.of(),budget(),new QueryMetrics())) {
            assertEquals(iri("a"),cursor.next().values().get("x")); assertFalse(cursor.hasNext());
        }
    }
    @Test void graphIsolationAndBoundLookupChooseSmallPostings() {
        var rows=new ArrayList<Quad>();
        for(int i=0;i<1000;i++) rows.add(Quad.triple(iri("s"+i),iri("p"),iri("o")));
        rows.add(new Quad(Optional.of(iri("g")),iri("s0"),iri("p"),iri("named")));
        var data=new MemoryRdfDataset("default",rows);
        var defaultSource=data.source(new LogicalPlan.Match(new GraphScope.Default(),var("s"),var("p"),var("o")));
        var metrics=new QueryMetrics();
        try(var cursor=defaultSource.open(Map.of("s",iri("s0")),budget(),metrics)) {
            assertEquals(iri("o"),cursor.next().values().get("o")); assertFalse(cursor.hasNext());
        }
        assertEquals(2,metrics.count(QueryMetrics.Counter.EXAMINED));
        var named=data.source(new LogicalPlan.Match(new GraphScope.Named(var("g")),var("s"),var("p"),var("o")));
        try(var cursor=named.open(Map.of("g",iri("g")),budget(),new QueryMetrics())) {
            assertEquals(iri("named"),cursor.next().values().get("o")); assertFalse(cursor.hasNext());
        }
    }
    @Test void openPinsTheBindingValuesAsWellAsTheDataset() {
        var data=new MemoryRdfDataset("default",List.of(Quad.triple(iri("a"),iri("p"),iri("o"))));
        var source=data.source(new LogicalPlan.Match(new GraphScope.Default(),var("s"),var("p"),var("o")));
        var bindings=new HashMap<String,QueryValue>();bindings.put("s",iri("a"));
        try(var cursor=source.open(bindings,budget(),new QueryMetrics())) {
            bindings.put("s",iri("other"));
            assertEquals(iri("a"),cursor.next().values().get("s"));assertFalse(cursor.hasNext());
        }
    }
    @Test void compoundIndexesReduceHighDegreeWorkAndKeepGraphAndTermChecks() {
        var quads=new ArrayList<Quad>();
        for(int i=0;i<1000;i++) {
            quads.add(Quad.triple(iri("hub"),iri("noise"+i),iri("target")));
            quads.add(Quad.triple(iri("s"+i),iri("p"),iri("o"+i)));
        }
        quads.add(Quad.triple(iri("hub"),iri("p"),iri("target")));
        quads.add(new Quad(Optional.of(iri("g")),iri("hub"),iri("p"),iri("target")));
        for(var mode:MemoryRdfDataset.IndexMode.values()) {
            var data=new MemoryRdfDataset("default",quads,mode);
            for(var pattern:List.of(
                    new LogicalPlan.Match(new GraphScope.Default(),new Slot.Constant(iri("hub")),new Slot.Constant(iri("p")),var("x")),
                    new LogicalPlan.Match(new GraphScope.Default(),var("x"),new Slot.Constant(iri("p")),new Slot.Constant(iri("target"))))) {
                var metrics=new QueryMetrics();
                try(var cursor=data.source(pattern).open(Map.of(),budget(),metrics)) {
                    cursor.next(); assertFalse(cursor.hasNext());
                }
                assertEquals(mode==MemoryRdfDataset.IndexMode.COMPOUND?2:1002,metrics.count(QueryMetrics.Counter.EXAMINED));
            }
        }
    }
    @Test void predicateNdvUsesGraphScopeWithoutScanningAtPlanningTime() {
        var quads=new ArrayList<Quad>();
        for(int i=0;i<100;i++) {
            quads.add(Quad.triple(iri("e"+i),iri("customer"),iri("c"+(i%10))));
            quads.add(new Quad(Optional.of(iri("g")),iri("e"+i),iri("customer"),iri("c"+i)));
        }
        var data=new MemoryRdfDataset("default",quads);
        for(var scope:List.of(new GraphScope.Default(),new GraphScope.Named(new Slot.Constant(iri("g"))))) {
            var source=data.source(new LogicalPlan.Match(scope,var("e"),new Slot.Constant(iri("customer")),var("c")));
            assertEquals(100,source.statistics().estimatedRows());
            assertEquals(scope instanceof GraphScope.Default?10d:100d,source.statistics().distinct().get("c"));
        }
    }
    @Test void projectedNativeScanKeepsBagsAndHiddenRepeatedVariableConstraints() {
        var data=new MemoryRdfDataset("default",List.of(Quad.triple(iri("a"),iri("p"),iri("a")),
                Quad.triple(iri("a"),iri("p"),iri("b")),Quad.triple(iri("b"),iri("p"),iri("b"))));
        var self=data.source(new LogicalPlan.Match(new GraphScope.Default(),var("hidden"),new Slot.Constant(iri("p")),var("hidden"))).project(Set.of());
        assertTrue(self.variables().isEmpty()); assertTrue(self.statistics().distinct().isEmpty());
        try(var cursor=self.open(Map.of(),budget(),new QueryMetrics())) {
            assertEquals(new QueryRow(Map.of()),cursor.next()); assertEquals(new QueryRow(Map.of()),cursor.next()); assertFalse(cursor.hasNext());
        }
        var projected=data.source(new LogicalPlan.Match(new GraphScope.Default(),var("s"),new Slot.Constant(iri("p")),var("o"))).project(Set.of("s"));
        try(var cursor=projected.open(Map.of("s",iri("a")),budget(),new QueryMetrics())) {
            assertEquals(new QueryRow(Map.of("s",iri("a"))),cursor.next());
            assertEquals(new QueryRow(Map.of("s",iri("a"))),cursor.next()); assertFalse(cursor.hasNext());
        }
        assertThrows(IllegalArgumentException.class,()->projected.project(Set.of("o")));
        assertThrows(IllegalArgumentException.class,()->projected.open(Map.of("o",iri("a")),budget(),new QueryMetrics()));
    }
    @Test void hiddenGraphVariableStillEnforcesGraphAndRepeatedSlotIdentity() {
        var data=new MemoryRdfDataset("default",List.of(
                new Quad(Optional.of(iri("g")),iri("g"),iri("p"),iri("o")),
                new Quad(Optional.of(iri("g")),iri("wrong"),iri("p"),iri("o")),
                Quad.triple(iri("g"),iri("p"),iri("o"))));
        var projected=data.source(new LogicalPlan.Match(new GraphScope.Named(var("hidden")),var("hidden"),new Slot.Constant(iri("p")),var("o"))).project(Set.of("o"));
        try(var cursor=projected.open(Map.of(),budget(),new QueryMetrics())) {
            assertEquals(new QueryRow(Map.of("o",iri("o"))),cursor.next()); assertFalse(cursor.hasNext());
        }
    }
}
