package io.euphorya.conformance.sparql;

import io.euphorya.conformance.support.*;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.query.QueryExecutionFactory;
import org.junit.jupiter.api.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ExpressionsIT {
    @BeforeAll static void reset() throws Exception{Evidence.reset("sparql-expressions");}
    @TestFactory List<DynamicTest> expressions(){
        var queries=new LinkedHashMap<String,String>();
        queries.put("numeric-value-equality","SELECT ?n WHERE {VALUES ?n {1 1.0 1e0 2} FILTER(?n=1)}");
        queries.put("term-identity","SELECT ?n WHERE {VALUES ?n {1 1.0 1e0 2} FILTER(sameTerm(?n,1))}");
        queries.put("comparison","SELECT ?n WHERE {VALUES ?n {-2 0 1 2.5 3e0} FILTER(?n>0 && ?n<=2.5)}");
        queries.put("unbound-filter","SELECT ?n WHERE {VALUES ?n {1 UNDEF 2} FILTER(?missing=1)}");
        queries.put("or-error","SELECT ?n WHERE {VALUES ?n {1 2} FILTER(?missing=1 || ?n=1)}");
        queries.put("and-error-false","SELECT ?n WHERE {VALUES ?n {1 2} FILTER(?missing=1 && false)}");
        queries.put("or-error-true","SELECT ?n WHERE {VALUES ?n {1 2} FILTER(?missing=1 || true)}");
        queries.put("not-bound","SELECT ?n WHERE {VALUES ?n {1 UNDEF 2} FILTER(!BOUND(?n))}");
        queries.put("in-error-match","SELECT ?n WHERE {VALUES ?n {1 2} FILTER(?n IN (?missing,1))}");
        queries.put("empty-in","SELECT ?n WHERE {VALUES ?n {1 UNDEF} FILTER(?n IN ())}");
        queries.put("empty-not-in","SELECT ?n WHERE {VALUES ?n {1 UNDEF} FILTER(?n NOT IN ())}");
        queries.put("empty-coalesce","SELECT (COALESCE() AS ?n) WHERE {}");
        queries.put("empty-function-prefix","PREFIX x:<urn:> SELECT ?s (CONCAT() AS ?empty) (COALESCE(COALESCE(),3) AS ?n) WHERE {?s x:p ?o}");
        queries.put("empty-function-lexical-boundaries","SELECT (coalesce( # comment\n ) AS ?error) (concat( # comment\n ) AS ?empty) ('COALESCE() CONCAT()' AS ?literal) WHERE {}");
        queries.put("empty-concat","SELECT (CONCAT() AS ?n) WHERE {}");
        queries.put("order-alias","SELECT (?n*2 AS ?d) WHERE {VALUES ?n {3 1 2}} ORDER BY DESC(?d) LIMIT 2");
        queries.put("not-in","SELECT ?n WHERE {VALUES ?n {1 2 3} FILTER(?n NOT IN (1,3))}");
        queries.put("if-lazy","SELECT (IF(?n=1,7,1/0) AS ?x) WHERE {VALUES ?n {1 2}}");
        queries.put("coalesce","SELECT (COALESCE(?missing,1/0,?n) AS ?x) WHERE {VALUES ?n {1 2}}");
        queries.put("bind-error","SELECT ?n ?x WHERE {VALUES ?n {0 1 2} BIND(4/?n AS ?x)}");
        queries.put("arithmetic","SELECT ((?n+2)*3-1 AS ?x) WHERE {VALUES ?n {1 2.5 3e0}}");
        queries.put("bind-chain","SELECT ?x ?y WHERE {VALUES ?n {1 2} BIND(?n+1 AS ?x) BIND(?x*2 AS ?y)}");
        queries.put("alias","SELECT (?n AS ?alias) WHERE {VALUES ?n {1 2}}");
        queries.put("types","SELECT ?n WHERE {VALUES ?n {1 <urn:a> 'text'} FILTER(isLiteral(?n) && !isIRI(?n))}");
        queries.put("numeric-types","SELECT ?n WHERE {VALUES ?n {1 'text' 'bad'^^<http://www.w3.org/2001/XMLSchema#integer>} FILTER(isNumeric(?n))}");
        queries.put("nan","SELECT ?n WHERE {VALUES ?n {'NaN'^^<http://www.w3.org/2001/XMLSchema#double> 1e0} FILTER(?n=?n)}");
        queries.put("nan-less-than","SELECT ?n WHERE {VALUES ?n {'NaN'^^<http://www.w3.org/2001/XMLSchema#double> 1e0} FILTER(?n<0)}");
        queries.put("boolean-comparison","SELECT ?n WHERE {VALUES ?n {true false} FILTER(?n >= false)}");
        queries.put("boolean-value","SELECT ?n WHERE {VALUES ?n {'1'^^<http://www.w3.org/2001/XMLSchema#boolean> true false} FILTER(?n=true)}");
        queries.put("string-length","SELECT (STRLEN(?s) AS ?n) WHERE {VALUES ?s {'hello' '😀a' ''}}");
        queries.put("language","SELECT ?s WHERE {VALUES ?s {'hello'@en 'bonjour'@fr 'plain'} FILTER(LANGMATCHES(LANG(?s),'en'))}");
        queries.put("string-contains","SELECT ?s WHERE {VALUES ?s {'abc' 'def' 'ABC'} FILTER(CONTAINS(LCASE(?s),'a'))}");
        queries.put("string-concat","SELECT (CONCAT(UCASE(?s),'-suffix') AS ?x) WHERE {VALUES ?s {'a' 'b'@en}}");
        queries.put("string-ends","SELECT ?s WHERE {VALUES ?s {'abc' 'abcd' 'bc'} FILTER(STRSTARTS(?s,'a') && STRENDS(?s,'c'))}");
        queries.put("datatype-str","SELECT (STR(DATATYPE(?n)) AS ?t) WHERE {VALUES ?n {1 'hi' 'hola'@es}}");
        queries.put("optional-condition","SELECT ?s ?v WHERE {?s <urn:p> ?o OPTIONAL {?s <urn:v> ?v FILTER(?v>1)}}");
        queries.put("optional-outer-reference","SELECT ?s ?v WHERE {?s <urn:p> ?o OPTIONAL {?s <urn:v> ?v FILTER(?o=?v)}}");
        queries.put("filter-join","SELECT ?s ?v WHERE {?s <urn:p> ?o . ?s <urn:v> ?v FILTER(?v>1)}");
        queries.put("filter-iri","SELECT ?s ?v WHERE {?s <urn:p> ?o . ?s <urn:v> ?v FILTER(?s=<urn:a>)}");
        queries.put("filter-numeric-lexical","SELECT ?s WHERE {?s <urn:v> ?v FILTER(?v=1)}");
        queries.put("filter-union","SELECT ?n WHERE {{VALUES ?n {1 2}} UNION {VALUES ?n {3 UNDEF}} FILTER(?n>=2)}");
        queries.put("filter-after-optional","SELECT ?s WHERE {?s <urn:p> ?o OPTIONAL {?s <urn:v> ?v} FILTER(!BOUND(?v))}");
        queries.put("filter-bind","SELECT ?s ?n WHERE {?s <urn:v> ?v BIND(?v*2 AS ?n) FILTER(?n>2)}");
        queries.put("division-error-filter","SELECT ?n WHERE {VALUES ?n {0 1 2} FILTER(1/?n>0)}");
        queries.put("order-ascending","SELECT ?n WHERE {VALUES ?n {3 1 2}} ORDER BY ?n");
        queries.put("order-descending-slice","SELECT ?n WHERE {VALUES ?n {3 1 5 2 4}} ORDER BY DESC(?n) LIMIT 2 OFFSET 1");
        queries.put("order-hidden-key","SELECT ?s WHERE {VALUES (?s ?n) {('c' 3) ('a' 1) ('b' 2)}} ORDER BY ?n");
        queries.put("order-distinct-limit","SELECT DISTINCT ?n WHERE {VALUES ?n {1 1 1 2 3}} ORDER BY ?n LIMIT 2");
        queries.put("order-unbound","SELECT ?n WHERE {VALUES ?n {2 UNDEF 1}} ORDER BY ?n");
        queries.put("order-expression","SELECT ?n WHERE {VALUES ?n {1 2 3}} ORDER BY (?n * -1)");
        queries.put("order-multiple","SELECT ?a ?b WHERE {VALUES (?a ?b) {(2 1) (1 1) (1 2)}} ORDER BY ?a DESC(?b)");
        queries.put("subquery-slice","SELECT ?n ?x WHERE {{SELECT ?n WHERE {VALUES ?n {3 1 2}} ORDER BY ?n LIMIT 2} VALUES (?n ?x) {(1 'a') (2 'b') (3 'c')}}");
        queries.put("subquery-scope","SELECT ?n ?x WHERE {{SELECT ?n WHERE {VALUES (?n ?x) {(1 'hidden')}}} VALUES ?x {'outer'}}");
        queries.put("subquery-distinct","SELECT ?n WHERE {{SELECT DISTINCT ?n WHERE {VALUES ?n {1 1 2}}} VALUES ?n {1 2}}");
        queries.put("reduced","SELECT REDUCED ?n WHERE {VALUES ?n {1 2 3}}");
        return queries.entrySet().stream().map(entry->DynamicTest.dynamicTest(entry.getKey(),()->Evidence.check("sparql-expressions",entry.getKey(),()->{
            var model=ModelFactory.createDefaultModel();
            try{
                for(String s:List.of("a","b","c"))model.add(model.createResource("urn:"+s),model.createProperty("urn:p"),model.createTypedLiteral(2));
                model.add(model.createResource("urn:a"),model.createProperty("urn:v"),model.createTypedLiteral(2));
                model.add(model.createResource("urn:b"),model.createProperty("urn:v"),model.createTypedLiteral("01","http://www.w3.org/2001/XMLSchema#integer"));
                model.add(model.createResource("urn:b"),model.createProperty("urn:v"),model.createTypedLiteral("1.0","http://www.w3.org/2001/XMLSchema#decimal"));
                var engine=RdfOracle.engine(model);
                try(var reference=QueryExecutionFactory.create(entry.getValue(),model)){
                    var expected=RdfOracle.expected(reference.execSelect());
                    for(boolean optimized:List.of(false,true)) {
                        var actual=RdfOracle.actual(engine,entry.getValue(),"urn:base:",optimized);
                        RdfOracle.assertBag(expected,actual);
                        if(entry.getKey().startsWith("order-"))assertEquals(expected.rows(),actual.rows(),"Ordered result sequence");
                    }
                }
            }finally{model.close();}
        }))).toList();
    }
}
