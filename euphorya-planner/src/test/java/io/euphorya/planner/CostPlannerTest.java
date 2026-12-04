package io.euphorya.planner;

import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class CostPlannerTest {
    private Relation relation(String id, double rows, String... vars) {
        var ndv = new HashMap<String,Double>(); for (String v : vars) ndv.put(v, rows);
        return new Relation(id, Set.of(vars), List.of(new Relation.AccessPath(id, rows, rows, 64, ndv)));
    }
    @Test void selectiveJoinPrecedesLargeJoinRegardlessOfInputOrder() {
        var large = relation("large", 100_000, "x");
        var medium = relation("medium", 10_000, "x");
        var small = relation("small", 10, "x");
        var planner = new CostPlanner();
        var plan = (PhysicalPlan.Join) planner.plan(List.of(large, medium, small), 1L << 20);
        assertEquals("large", ((PhysicalPlan.Scan) plan.right()).relation().id());
        assertEquals(10, plan.rows());
        assertEquals(plan.cost(), planner.plan(List.of(small, large, medium), 1L << 20).cost());
    }
    @Test void budgetChangesAlgorithmAndDisconnectedRelationsKeepCartesianProduct() {
        var a = relation("a", 1000, "x"); var b = relation("b", 1000, "x");
        var planner = new CostPlanner();
        assertEquals(PhysicalPlan.Algorithm.NESTED_LOOP, ((PhysicalPlan.Join) planner.plan(List.of(a,b), 1)).algorithm());
        assertEquals(PhysicalPlan.Algorithm.HASH, ((PhysicalPlan.Join) planner.plan(List.of(a,b), 1L << 20)).algorithm());
        var cross = (PhysicalPlan.Join) planner.plan(List.of(a, relation("c", 10, "y")), 1024);
        assertEquals(10_000, cross.rows()); assertEquals(PhysicalPlan.Algorithm.NESTED_LOOP, cross.algorithm());
    }
    @Test void fallbackRetainsEveryRelationAndSelectsCheaperEquivalentPath() {
        var relations = new ArrayList<Relation>();
        for (int i = 0; i < 12; i++) relations.add(relation("r" + i, i + 1, "x"));
        var plan = new CostPlanner().plan(relations, 1024);
        var seen = new HashSet<String>(); collect(plan, seen);
        assertEquals(12, seen.size());
        var scan = (PhysicalPlan.Scan) new CostPlanner().plan(List.of(new Relation("q", Set.of("x"), List.of(
                new Relation.AccessPath("full", 10, 1000, 8, Map.of()),
                new Relation.AccessPath("index", 10, 1, 8, Map.of())))), 1024);
        assertEquals("index", scan.path().id());
    }
    @Test void batchChoiceRequiresCapabilityCostAndMemory() {
        var l=new Relation.AccessPath("l",64,64,512,Map.of("x",64d));
        var r=new Relation.AccessPath("r",10000,10000,512,Map.of("x",10000d),Set.of("x"),4,0,32,35);
        var left=new PhysicalPlan.Scan(new Relation("l",Set.of("x"),List.of(l)),l);
        var right=new PhysicalPlan.Scan(new Relation("r",Set.of("x"),List.of(r)),r);
        var model=new JoinCostModel();
        assertEquals(PhysicalPlan.Algorithm.BATCHED_INDEX_NESTED_LOOP,model.choose(left,right,PlannerOptions.defaults(8L<<20)).algorithm());
        assertEquals(PhysicalPlan.Algorithm.INDEX_NESTED_LOOP,model.choose(left,right,new PlannerOptions(8L<<20,10,100000,true,true,true,true,false)).algorithm());
        assertEquals(PhysicalPlan.Algorithm.INDEX_NESTED_LOOP,model.choose(left,right,PlannerOptions.defaults(1024)).algorithm());
        assertThrows(IllegalArgumentException.class,()->new Relation.AccessPath("bad",1,1,64,Map.of(),Set.of(),1,0,65,1));
    }
    private void collect(PhysicalPlan p, Set<String> seen) {
        switch (p) {
            case PhysicalPlan.Modify ignored -> throw new AssertionError("Unexpected modifier in BGP fixture");
            case PhysicalPlan.Filter ignored -> throw new AssertionError("Unexpected FILTER in BGP fixture");
            case PhysicalPlan.Extend ignored -> throw new AssertionError("Unexpected BIND in BGP fixture");
            case PhysicalPlan.Minus ignored -> throw new AssertionError("Unexpected MINUS in BGP fixture");
            case PhysicalPlan.Values ignored -> { }
            case PhysicalPlan.Union ignored -> throw new AssertionError("Unexpected union in BGP fixture");
            case PhysicalPlan.Unit ignored -> { }
            case PhysicalPlan.Scan s -> assertTrue(seen.add(s.relation().id()));
            case PhysicalPlan.CompatibilityJoin j -> { collect(j.left(), seen); collect(j.right(), seen); }
            case PhysicalPlan.Join j -> { collect(j.left(), seen); collect(j.right(), seen); }
        }
    }
    @Test void choosesIndexedAlternativeEvenWhenItsFullScanCostsMore() {
        var left = relation("small", 5, "x");
        var right = new Relation("large", Set.of("x"), List.of(
                new Relation.AccessPath("scan", 100_000, 100_000, 64, Map.of("x",100_000d)),
                new Relation.AccessPath("seek", 100_000, 200_000, 64, Map.of("x",100_000d), Set.of("x"), 2)));
        var plan = (PhysicalPlan.Join)new CostPlanner().plan(List.of(right,left), 1L<<20);
        assertEquals(PhysicalPlan.Algorithm.INDEX_NESTED_LOOP, plan.algorithm());
        assertEquals("seek", ((PhysicalPlan.Scan)plan.right()).path().id());
    }
    @Test void bushySearchCanReduceBothSidesBeforeJoining() {
        var a = relation("a", 1, "x"); var d = relation("d", 1, "z");
        var b = new Relation("b", Set.of("x","y"), List.of(new Relation.AccessPath("b", 1_000_000, 1_000_000, 64, Map.of("x",1_000_000d,"y",100d))));
        var c = new Relation("c", Set.of("y","z"), List.of(new Relation.AccessPath("c", 1_000_000, 1_000_000, 64, Map.of("z",1_000_000d,"y",100d))));
        var result = new CostPlanner().optimize(List.of(a,b,c,d), PlannerOptions.defaults(1L<<20));
        var join = assertInstanceOf(PhysicalPlan.Join.class,result.plan());
        assertInstanceOf(PhysicalPlan.Join.class,join.left());
        assertInstanceOf(PhysicalPlan.Join.class,join.right());
        assertFalse(result.usedFallback());
    }
    @Test void fallbackTriesASelectiveLakeKeyInsteadOfCommittingToTheCheapestReferenceSeed() {
        var reference=new Relation("reference",Set.of("city"),List.of(new Relation.AccessPath("scan",1,1,64,Map.of("city",1d))));
        var key=new Relation("key",Set.of("row"),List.of(new Relation.AccessPath("seek",1,7,64,Map.of("row",1d))));
        var lake=new Relation("lake",Set.of("row","city"),List.of(
                new Relation.AccessPath("scan",1000,1000,64,Map.of("row",1000d,"city",10d)),
                new Relation.AccessPath("seek",1000,1001,64,Map.of("row",1000d,"city",10d),Set.of("row"),1)));
        var planner=new CostPlanner();var input=List.of(reference,key,lake);
        var single=planner.optimize(input,new PlannerOptions(1L<<20,2,1,true));
        var multi=planner.optimize(input,new PlannerOptions(1L<<20,2,100000,true));
        assertTrue(multi.usedFallback());assertTrue(multi.plan().cost()<single.plan().cost()/10);
        var seen=new HashSet<String>();collect(multi.plan(),seen);assertEquals(Set.of("reference","key","lake"),seen);
        assertEquals(Explain.text(multi.plan()),Explain.text(planner.optimize(List.of(lake,key,reference),new PlannerOptions(1L<<20,2,100000,true)).plan()));
    }
    @Test void candidateLimitFallsBackWithoutLosingRelations() {
        var result = new CostPlanner().optimize(List.of(relation("a",5,"x"),relation("b",10,"x"),relation("c",20,"y")),new PlannerOptions(1024,10,1,true));
        assertTrue(result.usedFallback()); assertEquals(1,result.candidates());
        var seen = new HashSet<String>(); collect(result.plan(),seen); assertEquals(Set.of("a","b","c"),seen);
    }
    @Test void correlatedSharedKeysDoNotMultiplySelectivityWithoutEvidence() {
        var result = new CostPlanner().plan(List.of(relation("a",100,"x","y"),relation("b",100,"x","y")),1L<<20);
        assertEquals(100,result.rows());
    }
    @Test void memoChoiceRequiresRepeatedKeysAndEnoughEstimatedMemory() {
        var leftPath=new Relation.AccessPath("events",5000,5000,64,Map.of("x",10d));
        var rightPath=new Relation.AccessPath("names",10000,10000,64,Map.of("x",10000d),Set.of("x"),2);
        var left=new PhysicalPlan.Scan(new Relation("events",Set.of("x"),List.of(leftPath)),leftPath);
        var right=new PhysicalPlan.Scan(new Relation("names",Set.of("x"),List.of(rightPath)),rightPath);
        var model=new JoinCostModel();
        assertEquals(PhysicalPlan.Algorithm.MEMOIZED_INDEX_NESTED_LOOP,model.choose(left,right,PlannerOptions.defaults(1L<<20)).algorithm());
        for(var options:List.of(PlannerOptions.defaults(1),new PlannerOptions(1L<<20,10,100_000,true,false)))
            assertEquals(PhysicalPlan.Algorithm.INDEX_NESTED_LOOP,model.choose(left,right,options).algorithm());
        var uniquePath=new Relation.AccessPath("unique",5000,5000,64,Map.of("x",5000d));
        var unique=new PhysicalPlan.Scan(new Relation("unique",Set.of("x"),List.of(uniquePath)),uniquePath);
        assertNotEquals(PhysicalPlan.Algorithm.MEMOIZED_INDEX_NESTED_LOOP,model.choose(unique,right,PlannerOptions.defaults(1L<<20)).algorithm());
    }
    @Test void chargesIndexConstructionOnceAndAvoidsUnfinishedExistenceBuilds() {
        var l=relation("l",10,"x");var left=new PhysicalPlan.Scan(l,l.paths().getFirst());
        for(double setup:new double[]{0,1000000}) {
            var path=new Relation.AccessPath("lazy",1000,1000,64,Map.of("x",1000d),Set.of("x"),1,setup);
            var r=new Relation("r",Set.of("x"),List.of(path));var right=new PhysicalPlan.Scan(r,path);
            var join=new JoinCostModel().choose(left,right,PlannerOptions.defaults(1L<<20));
            assertEquals(setup==0?PhysicalPlan.Algorithm.INDEX_NESTED_LOOP:PhysicalPlan.Algorithm.HASH,join.algorithm());
            if(setup>0)assertSame(join,new DistinctJoinOptimizer().optimize(join,Set.of("x"),PlannerOptions.defaults(1L<<20)));
        }
    }
}
