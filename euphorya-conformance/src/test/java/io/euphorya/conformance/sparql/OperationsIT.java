package io.euphorya.conformance.sparql;

import io.euphorya.conformance.support.*;
import io.euphorya.algebra.QueryRequest;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.query.QueryExecutionFactory;
import org.junit.jupiter.api.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class OperationsIT {
    @BeforeAll static void reset() throws Exception{Evidence.reset("sparql-operations");}
    @TestFactory List<DynamicTest> operations(){
        var queries=new LinkedHashMap<String,String>();
        queries.put("union-bags","SELECT ?s WHERE {{?s <urn:p> ?o} UNION {?s <urn:p> ?o}}");
        queries.put("union-nullable","SELECT ?s ?x WHERE {{?s <urn:p> ?o} UNION {VALUES ?x {<urn:a> UNDEF}}}");
        queries.put("union-optional","SELECT ?s ?x WHERE {{VALUES ?s {<urn:a>}} UNION {VALUES ?x {UNDEF}} OPTIONAL {?s <urn:p> ?x}}");
        queries.put("values-bags","SELECT ?s WHERE {VALUES ?s {<urn:a> <urn:a> <urn:b>}}");
        queries.put("values-undef","SELECT ?s ?x WHERE {VALUES (?s ?x) {(<urn:a> UNDEF) (UNDEF <urn:b>) (UNDEF UNDEF)}}");
        queries.put("values-empty","SELECT ?s WHERE {VALUES ?s {}}");
        queries.put("values-join","SELECT ?s ?o WHERE {VALUES ?s {<urn:a> UNDEF} ?s <urn:p> ?o}");
        queries.put("union-distinct","SELECT DISTINCT ?s WHERE {{?s <urn:p> ?o} UNION {?s <urn:p> ?o}}");
        queries.put("union-limit","SELECT ?s WHERE {{VALUES ?s {<urn:a> <urn:b>}} UNION {VALUES ?s {<urn:c>}}} LIMIT 1");
        queries.put("minus-bags","SELECT ?s WHERE {VALUES ?s {<urn:a> <urn:a> <urn:b> <urn:b>} MINUS {VALUES ?s {<urn:a>}}}");
        queries.put("minus-disjoint","SELECT ?s WHERE {VALUES ?s {<urn:a>} MINUS {VALUES ?x {<urn:a>}}}");
        queries.put("minus-undef","SELECT ?s ?x WHERE {VALUES (?s ?x) {(UNDEF <urn:a>) (<urn:b> UNDEF)} MINUS {VALUES ?s {<urn:b> UNDEF}}}");
        queries.put("minus-empty-mapping","SELECT ?s WHERE {VALUES ?s {<urn:a> <urn:a>} MINUS {}}");
        queries.put("minus-union","SELECT ?s WHERE {{?s <urn:p> ?o} UNION {VALUES ?s {<urn:b>}} MINUS {VALUES ?s {<urn:a>}}}");
        queries.put("ask-true","ASK {VALUES ?s {<urn:a>} ?s <urn:p> ?o}");
        queries.put("ask-false","ASK {VALUES ?s {<urn:absent>} ?s <urn:p> ?o}");
        queries.put("ask-unit","ASK {}");
        return queries.entrySet().stream().map(entry->DynamicTest.dynamicTest(entry.getKey(),()->Evidence.check("sparql-operations",entry.getKey(),()->{
            var model=ModelFactory.createDefaultModel();
            try {
                model.add(model.createResource("urn:a"),model.createProperty("urn:p"),model.createResource("urn:b"));
                model.add(model.createResource("urn:c"),model.createProperty("urn:p"),model.createResource("urn:d"));
                var engine=RdfOracle.engine(model);
                try(var reference=QueryExecutionFactory.create(entry.getValue(),model)){
                    if(entry.getKey().startsWith("ask"))
                        assertEquals(reference.execAsk(),engine.ask(QueryRequest.sparql(entry.getValue(),"urn:base:"),RdfOracle.budget()));
                    else{
                        var expected=RdfOracle.expected(reference.execSelect());
                        for(boolean optimize:List.of(false,true))
                            RdfOracle.assertBag(expected,RdfOracle.actual(engine,entry.getValue(),"urn:base:",optimize));
                    }
                }
            } finally{model.close();}
        }))).toList();
    }
}
