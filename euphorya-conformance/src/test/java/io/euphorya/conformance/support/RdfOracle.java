package io.euphorya.conformance.support;

import io.euphorya.algebra.QueryRequest;
import io.euphorya.engine.EuphoryaEngine;
import io.euphorya.model.*;
import io.euphorya.rdf.memory.MemoryRdfDataset;
import io.euphorya.runtime.ResultStage;
import io.euphorya.planner.PlannerOptions;
import io.euphorya.source.QueryBudget;
import org.apache.jena.query.*;
import org.apache.jena.rdf.model.*;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static io.euphorya.source.QueryMetrics.Counter.*;

/** Independent reference evaluation and blank-node-isomorphic result BAG comparison. */
public final class RdfOracle {
    public static QueryBudget budget(){return new QueryBudget(32L<<20,0,Instant.now().plusSeconds(30),()->false);}
    public static Term term(RDFNode value) {
        if(value.isURIResource())return new Term.Iri(value.asResource().getURI());
        if(value.isAnon())return new Term.BlankNode("fixture",value.asResource().getId().getLabelString());
        var literal=value.asLiteral();String language=literal.getLanguage();
        return new Term.Literal(literal.getLexicalForm(),new Term.Iri(literal.getDatatypeURI()),language.isEmpty()?Optional.empty():Optional.of(language));
    }
    public static EuphoryaEngine engine(Model model) {
        var quads=new ArrayList<Quad>();var rows=model.listStatements();
        try {while(rows.hasNext()){var row=rows.next();quads.add(Quad.triple(term(row.getSubject()),(Term.Iri)term(row.getPredicate()),term(row.getObject())));}}
        finally{rows.close();}
        return new EuphoryaEngine(new MemoryRdfDataset("default",quads));
    }
    public record Results(List<String> columns,List<QueryRow> rows) {}
    public static Results expected(ResultSet results) {
        var columns=List.copyOf(results.getResultVars());var rows=new ArrayList<QueryRow>();
        while(results.hasNext()) {var result=results.next();var values=new HashMap<String,QueryValue>();
            for(String column:columns)if(result.contains(column))values.put(column,term(result.get(column)));
            rows.add(new QueryRow(values));}
        return new Results(columns,rows);
    }
    public static Results actual(EuphoryaEngine engine,String query,String base,boolean optimized) {
        var budget=budget();var options=optimized?PlannerOptions.defaults(budget.memoryBytes()):new PlannerOptions(budget.memoryBytes(),10,100000,false,false,false,false,false,false);
        var prepared=engine.prepare(QueryRequest.sparql(query,base),options,budget);
        var columns=prepared.stages().stream().filter(s->s instanceof ResultStage.Project).map(s->((ResultStage.Project)s).variables()).reduce((a,b)->b).orElseThrow();
        try(var execution=prepared.execute(budget)) {
            var rows=new ArrayList<QueryRow>();execution.forEachRemaining(rows::add);
            assertEquals(0,execution.metrics().retainedBytes());assertEquals(execution.metrics().count(CURSORS_OPENED),execution.metrics().count(CURSORS_CLOSED));
            return new Results(columns,rows);
        }
    }
    public static void assertBag(Results expected,Results actual) {
        assertEquals(new HashSet<>(expected.columns()),new HashSet<>(actual.columns()),"Output columns");
        assertEquals(expected.rows().size(),actual.rows().size(),"Result multiplicity");
        var left=bagGraph(expected);var right=bagGraph(actual);
        try{assertTrue(left.isIsomorphicWith(right),()->"Result bags differ\nexpected="+expected+"\nactual="+actual);}
        finally{left.close();right.close();}
    }
    private static Model bagGraph(Results results) {
        var model=ModelFactory.createDefaultModel();var root=model.createResource("urn:euphorya:result");
        var rowPredicate=model.createProperty("urn:euphorya:row");var termNodes=new HashMap<Term.BlankNode,Resource>();
        for(var row:results.rows()) {
            var solution=model.createResource();root.addProperty(rowPredicate,solution);
            for(var entry:row.values().entrySet()) {
                RDFNode value=switch((Term)entry.getValue()) {
                    case Term.Iri iri -> model.createResource(iri.value());
                    case Term.BlankNode blank -> termNodes.computeIfAbsent(blank,k->model.createResource());
                    case Term.Literal literal -> literal.language().isPresent()?model.createLiteral(literal.lexical(),literal.language().get()):model.createTypedLiteral(literal.lexical(),literal.datatype().value());
                };
                solution.addProperty(model.createProperty("urn:euphorya:column:"+java.net.URLEncoder.encode(entry.getKey(),java.nio.charset.StandardCharsets.UTF_8)),value);
            }
        }
        return model;
    }
}
