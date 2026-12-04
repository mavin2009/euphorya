package io.euphorya.engine.internal.cache;

import io.euphorya.algebra.*;
import io.euphorya.engine.PreparedSelect;
import io.euphorya.engine.internal.compile.QueryTemplate;
import io.euphorya.model.*;
import io.euphorya.planner.*;
import io.euphorya.source.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class PlanMetadataWeightTest {
    @Test void longTermsAndVersionVectorsParticipateInAdmission() {
        var request = QueryRequest.sparql("SELECT ?s WHERE {}", "urn:base:");
        var small = QueryTemplate.of(new ParsedQuery(QueryLanguage.SPARQL_11, "default", new LogicalPlan.Unit()));
        long baseline = PlanMetadataWeight.template(request, small, Long.MAX_VALUE);
        var term = new Term.Literal("x".repeat(20_000), new Term.Iri("urn:type"), Optional.empty());
        var large = QueryTemplate.of(new ParsedQuery(QueryLanguage.SPARQL_11, "default", new LogicalPlan.Match(new GraphScope.Default(),
                new Slot.Variable("s"), new Slot.Constant(new Term.Iri("urn:p")), new Slot.Constant(term))));
        assertTrue(PlanMetadataWeight.template(request, large, Long.MAX_VALUE) > baseline + 40_000);
        assertEquals(Long.MAX_VALUE, PlanMetadataWeight.template(request, large, baseline + 1000));
        var physical = new PhysicalPlan.Unit();
        var plan = new PreparedSelect(new ExecutionPlan(QueryLanguage.SPARQL_11, "default", physical),
                new PlanningResult(physical, 0, false, "unit"), Map.of(), List.of(), "snapshot");
        var bigVersion = new PlanningVersion("snapshot", 1, Collections.nCopies(100_000, PlanningVersion.snapshot("table")));
        assertEquals(Long.MAX_VALUE, PlanMetadataWeight.sparql(request, bigVersion, plan, 1L << 20));
    }

    @Test void expressionsInSortFilterAndAssignmentsParticipateInCacheAdmission(){
        var request=QueryRequest.sparql("SELECT ?v WHERE {}", "urn:base:");
        var literal=new Term.Literal("x".repeat(20000),new Term.Iri("http://www.w3.org/2001/XMLSchema#string"),Optional.empty());
        var expression=new RdfExpression.Constant(literal);
        var condition=new RdfExpression.Call(RdfExpression.Op.SAME_TERM,List.of(new RdfExpression.Variable("v"),expression));
        var logical=new LogicalPlan.Order(new LogicalPlan.Filter(new LogicalPlan.Extend(new LogicalPlan.Unit(),"v",expression),condition),List.of(new SolutionModifier.Key(expression,true)));
        var template=QueryTemplate.of(new ParsedQuery(QueryLanguage.SPARQL_11,"default",logical));
        long weight=PlanMetadataWeight.template(request,template,Long.MAX_VALUE);
        assertTrue(weight>40000&&weight<100000);assertEquals(Long.MAX_VALUE,PlanMetadataWeight.template(request,template,8192));
        var physical=new PhysicalPlan.Modify(new PhysicalPlan.Filter(new PhysicalPlan.Extend(new PhysicalPlan.Unit(),"v",expression),condition),new SolutionModifier.Order(logical.keys(),1));
        var plan=new PreparedSelect(new ExecutionPlan(QueryLanguage.SPARQL_11,"default",physical),new PlanningResult(physical,0,false,"test"),Map.of(),List.of(),"snapshot");
        long physicalWeight=PlanMetadataWeight.sparql(request,PlanningVersion.snapshot("snapshot"),plan,Long.MAX_VALUE);
        assertTrue(physicalWeight>40000&&physicalWeight<100000);
        assertEquals(Long.MAX_VALUE,PlanMetadataWeight.sparql(request,PlanningVersion.snapshot("snapshot"),plan,8192));
    }
    @Test void weighingDoesNotInspectSourceHandlesOrReadStatistics() {
        var source = new ScanSource() {
            public Set<String> variables() { throw new AssertionError("Inspected source"); }
            public Set<String> lookupVariables() { throw new AssertionError("Inspected source"); }
            public Statistics statistics() { throw new AssertionError("Inspected source"); }
            public CloseableIterator<QueryRow> open(Map<String, QueryValue> bindings, QueryBudget budget, QueryMetrics metrics) { throw new AssertionError("Read rows"); }
        };
        var physical = new PhysicalPlan.Unit();
        var plan = new PreparedSelect(new ExecutionPlan(QueryLanguage.SPARQL_11, "default", physical),
                new PlanningResult(physical, 0, false, "unit"), Map.of("scan", source), List.of(), "snapshot");
        long weight = PlanMetadataWeight.sparql(QueryRequest.sparql("SELECT ?s WHERE {}", "urn:base:"), PlanningVersion.snapshot("s"), plan, 1L << 20);
        assertTrue(weight > 0 && weight < 1L << 20);
    }
}
