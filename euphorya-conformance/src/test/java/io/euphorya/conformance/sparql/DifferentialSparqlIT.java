package io.euphorya.conformance.sparql;
import io.euphorya.conformance.support.Evidence;
import io.euphorya.conformance.support.RdfOracle;

import org.apache.jena.rdf.model.*;
import org.apache.jena.query.*;
import org.junit.jupiter.api.*;
import java.util.*;

/** Reproducible generated workloads, compared with an independent evaluator and optimization disabled. */
class DifferentialSparqlIT {
    @BeforeAll static void reset() throws Exception{Evidence.reset("sparql-differential");}
    @TestFactory List<DynamicTest> generatedBags(){
        var tests=new ArrayList<DynamicTest>();
        for(int seed=0;seed<40;seed++){int selected=seed;tests.add(DynamicTest.dynamicTest("seed-"+seed,()->Evidence.check("sparql-differential","seed-"+selected,()->run(selected))));}
        return tests;
    }
    void run(int seed){
        var model=ModelFactory.createDefaultModel();var random=new Random(seed);
        try {
            for(int i=0;i<18;i++) {
                var subject=model.createResource("urn:n"+i);
                subject.addProperty(model.createProperty("urn:name"),model.createLiteral("Name"+(i%4)));
                for(int j=0;j<random.nextInt(5);j++)subject.addProperty(model.createProperty("urn:knows"),model.createResource("urn:n"+random.nextInt(18)));
                if(random.nextBoolean())subject.addProperty(model.createProperty("urn:active"),model.createResource("urn:yes"));
                if(i%3==0)subject.addProperty(model.createProperty("urn:knows"),subject);
            }
            var engine=RdfOracle.engine(model);
            for(String query:List.of(
                    "SELECT ?name WHERE {?a <urn:knows> ?b . ?b <urn:name> ?name}",
                    "SELECT DISTINCT ?name WHERE {?a <urn:knows> ?b . ?b <urn:name> ?name}",
                    "SELECT ?name WHERE {?b <urn:name> ?name . ?a <urn:knows> ?b}",
                    "SELECT ?a WHERE {?a <urn:knows> ?a}",
                    "SELECT ?name WHERE {?a <urn:active> <urn:yes> . ?a <urn:knows> ?b . ?b <urn:name> ?name}",
                    "SELECT ?missing WHERE {?a <urn:knows> ?b}",
                    "SELECT ?a ?b WHERE {?a <urn:name> ?name OPTIONAL {?a <urn:knows> ?b}}",
                    "SELECT ?name WHERE {?a <urn:name> ?name OPTIONAL {?a <urn:knows> ?b}}",
                    "SELECT DISTINCT ?name WHERE {?a <urn:name> ?name OPTIONAL {?a <urn:knows> ?b}}",
                    "SELECT * WHERE {?a <urn:name> ?name OPTIONAL {?a <urn:knows> ?b . ?b <urn:active> <urn:yes>}}",
                    "SELECT * WHERE {?a <urn:name> ?name OPTIONAL {?a <urn:knows> ?b OPTIONAL {?b <urn:active> <urn:yes>}}}",
                    "SELECT * WHERE {?a <urn:name> ?name OPTIONAL {?a <urn:missing> ?b} . ?b <urn:active> <urn:yes>}",
                    "SELECT * WHERE {?a <urn:active> <urn:yes> OPTIONAL {?b <urn:name> ?name OPTIONAL {?a <urn:knows> ?b}}}",
                    "SELECT * WHERE {OPTIONAL {?a <urn:missing> ?b} OPTIONAL {?b <urn:active> <urn:yes>}}",
                    "SELECT * WHERE {}")) {
                RdfOracle.Results expected;
                try(var reference=QueryExecutionFactory.create(query,model)){expected=RdfOracle.expected(reference.execSelect());}
                RdfOracle.assertBag(expected,RdfOracle.actual(engine,query,"urn:base:",true));
                RdfOracle.assertBag(expected,RdfOracle.actual(engine,query,"urn:base:",false));
            }
        }finally{model.close();}
    }
}
