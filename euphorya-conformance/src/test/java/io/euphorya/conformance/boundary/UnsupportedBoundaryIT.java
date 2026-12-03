package io.euphorya.conformance.boundary;
import io.euphorya.conformance.support.Evidence;
import io.euphorya.conformance.support.RdfOracle;

import io.euphorya.algebra.*;
import io.euphorya.engine.EuphoryaEngine;
import io.euphorya.model.*;
import io.euphorya.source.*;
import org.junit.jupiter.api.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** Valid but unsupported constructs must be rejected, never ignored or partially evaluated. */
class UnsupportedBoundaryIT {
    @BeforeAll static void reset() throws Exception{Evidence.reset("unsupported-boundary");}
    @TestFactory List<DynamicTest> rejectedBeforeSourceRows(){
        RdfDataset rdf=new RdfDataset(){
            public String name(){return "default";}public String version(){return "test";}
            public ScanSource source(LogicalPlan.Match pattern){throw new AssertionError("Unsupported query reached RDF source resolution");}
        };
        PropertyGraphSource graph=new PropertyGraphSource(){
            public String name(){return "g";}public String version(){return "test";}
            public long estimateNodes(Set<String> labels){return 1;}
            public CloseableIterator<Node> nodes(Set<String> labels,QueryBudget budget,QueryMetrics metrics){throw new AssertionError("Unsupported query read nodes");}
            public Optional<Node> node(GraphValue.EntityId id,QueryBudget budget,QueryMetrics metrics){throw new AssertionError("Unsupported query read node");}
            public CloseableIterator<Edge> edges(GraphValue.EntityId id,PropertyPattern.Direction direction,Set<String> types,QueryBudget budget,QueryMetrics metrics){throw new AssertionError("Unsupported query read edges");}
        };
        var engine=new EuphoryaEngine(rdf,graph);var cases=new LinkedHashMap<String,QueryRequest>();
        cases.put("sparql-filter",QueryRequest.sparql("SELECT ?s WHERE {?s ?p ?o FILTER(?o = 1)}","urn:base:"));
        cases.put("sparql-optional-filter",QueryRequest.sparql("SELECT ?s WHERE {?s ?p ?o OPTIONAL {?s <urn:x> ?v FILTER(?v = 1)}}","urn:base:"));
        cases.put("sparql-union",QueryRequest.sparql("SELECT ?s WHERE {{?s <urn:a> ?o} UNION {?s <urn:b> ?o}}","urn:base:"));
        cases.put("sparql-from",QueryRequest.sparql("SELECT ?s FROM <urn:graph> WHERE {?s ?p ?o}","urn:base:"));
        cases.put("sparql-ask",QueryRequest.sparql("ASK {?s ?p ?o}","urn:base:"));
        cases.put("sparql-construct",QueryRequest.sparql("CONSTRUCT {?s ?p ?o} WHERE {?s ?p ?o}","urn:base:"));
        cases.put("sparql-aggregate",QueryRequest.sparql("SELECT (COUNT(*) AS ?count) WHERE {?s ?p ?o}","urn:base:"));
        cases.put("sparql-order",QueryRequest.sparql("SELECT ?s WHERE {?s ?p ?o} ORDER BY ?s","urn:base:"));
        cases.put("sparql-path",QueryRequest.sparql("SELECT ?s WHERE {?s <urn:p>+ ?o}","urn:base:"));
        cases.put("sparql-service",QueryRequest.sparql("SELECT ?s WHERE {SERVICE <http://example.invalid/> {?s ?p ?o}}","urn:base:"));
        cases.put("cypher-filter",QueryRequest.cypher("MATCH (n) WHERE n.age > 1 RETURN n","g"));
        cases.put("cypher-multihop",QueryRequest.cypher("MATCH (a)-->(b)-->(c) RETURN a","g"));
        cases.put("cypher-variable-path",QueryRequest.cypher("MATCH (a)-[*1..3]->(b) RETURN a","g"));
        cases.put("cypher-update",QueryRequest.cypher("MATCH (n) SET n.x=1 RETURN n","g"));
        cases.put("cypher-with",QueryRequest.cypher("MATCH (n) WITH n RETURN n","g"));
        cases.put("cypher-return-star",QueryRequest.cypher("MATCH (n) RETURN *","g"));
        return cases.entrySet().stream().map(entry->DynamicTest.dynamicTest(entry.getKey(),()->Evidence.check("unsupported-boundary",entry.getKey(),()->
                assertThrows(UnsupportedOperationException.class,()->{try(var execution=engine.query(entry.getValue(),RdfOracle.budget())){execution.hasNext();}})))).toList();
    }
}
