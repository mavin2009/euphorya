package io.euphorya.planner;

import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class DistinctJoinOptimizerTest {
    private static PhysicalPlan.Scan scan(String id, Set<String> vars, double rows, double lookup) {
        var ndv=new HashMap<String,Double>(); for(String v:vars) ndv.put(v,100d);
        var path=new Relation.AccessPath(id,rows,rows,64,ndv,Set.of("s"),lookup);
        return new PhysicalPlan.Scan(new Relation(id,vars,List.of(path)),path);
    }
    @Test void considersBothOrientationsAndReportsOnlyOuterSchemaAndWidth() {
        var names=scan("names",Set.of("s","name"),100,2);
        var tags=scan("tags",Set.of("s","tag"),10000,101);
        var original=new PhysicalPlan.Join(tags,names,PhysicalPlan.Algorithm.HASH,10000,30000,Map.of());
        var result=(PhysicalPlan.Join)new DistinctJoinOptimizer().optimize(original,Set.of("name"),PlannerOptions.defaults(1L<<20));
        assertEquals(PhysicalPlan.Algorithm.INDEX_SEMI_JOIN,result.algorithm());
        assertSame(names,result.left()); assertEquals(names.variables(),result.variables());
        assertEquals(names.rowBytes(),result.rowBytes()); assertEquals(100,result.rows());
        assertEquals(PhysicalPlan.BuildSide.NONE,result.buildSide());
        assertTrue(result.cost()<original.cost());
    }
    @Test void requiresHiddenInnerValuesUsableLookupEnabledOptionsAndLowerCost() {
        var left=scan("left",Set.of("s","name"),100,2);
        var right=scan("right",Set.of("s","tag"),10000,101);
        var original=new PhysicalPlan.Join(left,right,PhysicalPlan.Algorithm.HASH,10000,30000,Map.of());
        var optimizer=new DistinctJoinOptimizer(); var enabled=PlannerOptions.defaults(1L<<20);
        assertSame(original,optimizer.optimize(original,Set.of("name","tag"),enabled));
        assertSame(original,optimizer.optimize(original,Set.of("name"),new PlannerOptions(1L<<20,10,100000,false)));
        assertSame(original,optimizer.optimize(original,Set.of("name"),new PlannerOptions(1L<<20,10,100000,true,true,false)));
        var cheap=new PhysicalPlan.Join(left,right,PhysicalPlan.Algorithm.HASH,10000,1,Map.of());
        assertSame(cheap,optimizer.optimize(cheap,Set.of("name"),enabled));
        var noLookup=new Relation.AccessPath("full",10000,10000,64,Map.of("s",100d,"tag",100d));
        var full=new PhysicalPlan.Scan(new Relation("full",Set.of("s","tag"),List.of(noLookup)),noLookup);
        var unavailable=new PhysicalPlan.Join(left,full,PhysicalPlan.Algorithm.HASH,10000,30000,Map.of());
        assertSame(unavailable,optimizer.optimize(unavailable,Set.of("name"),enabled));
    }
}
