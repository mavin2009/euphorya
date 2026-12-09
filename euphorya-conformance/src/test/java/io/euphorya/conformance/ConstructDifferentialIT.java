package io.euphorya.conformance;

import io.euphorya.algebra.QueryRequest;
import io.euphorya.engine.EuphoryaEngine;
import io.euphorya.model.*;
import io.euphorya.rdf.memory.MemoryRdfDataset;
import io.euphorya.source.QueryBudget;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.query.*;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ConstructDifferentialIT {
    static Node node(Term term) {
        return switch (term) {
            case Term.Iri i -> NodeFactory.createURI(i.value());
            case Term.BlankNode b -> NodeFactory.createBlankNode(b.scope() + ":" + b.label());
            case Term.Literal l -> l.language().isPresent() ? NodeFactory.createLiteralLang(l.lexical(), l.language().get())
                    : NodeFactory.createLiteralDT(l.lexical(), org.apache.jena.datatypes.TypeMapper.getInstance().getSafeTypeByName(l.datatype().value()));
        };
    }
    @Test void graphIsomorphismAgainstIndependentEvaluator() {
        var data = List.of(Quad.triple(new Term.Iri("urn:self"), new Term.Iri("urn:p"), new Term.Iri("urn:self")), Quad.triple(new Term.Iri("urn:a"), new Term.Iri("urn:p"), new Term.Iri("urn:b")),
                Quad.triple(new Term.Iri("urn:b"), new Term.Iri("urn:p"), new Term.Iri("urn:c")),
                Quad.triple(new Term.BlankNode("source", "x"), new Term.Iri("urn:q"), new Term.Literal("bonjour", new Term.Iri("http://www.w3.org/1999/02/22-rdf-syntax-ns#langString"), Optional.of("fr"))));
        var engine = new EuphoryaEngine(new MemoryRdfDataset("default", data));
        var source = ModelFactory.createDefaultModel();
        for (var q : data) source.getGraph().add(org.apache.jena.graph.Triple.create(node(q.subject()), node(q.predicate()), node(q.object())));
        var queries = List.of(
                "CONSTRUCT {<urn:s> <urn:list> (1 2)} WHERE {VALUES ?v {1 2}}",
                "BASE <http://example.org/> CONSTRUCT {<out> <name> \"résumé\"@fr} WHERE {}",
                "CONSTRUCT WHERE {_:s <urn:p> ?o}",
                "CONSTRUCT {_:s <urn:p> ?o} WHERE {_:s <urn:p> ?o}",
                "CONSTRUCT {_:euphorya_construct_0 <urn:p> ?o} WHERE {_:euphorya_construct_0 <urn:p> ?o}",
                "CONSTRUCT WHERE {[] <urn:p> ?o}",
                "CONSTRUCT WHERE {?s <urn:p> ?s}",
                "CONSTRUCT WHERE {?s ?p ?o}",
                "CONSTRUCT {} WHERE {?s ?p ?o}",
                "CONSTRUCT WHERE {}",
                "CONSTRUCT {<urn:s> <urn:p> <urn:o>} WHERE {}",
                "PREFIX x:<urn:> CONSTRUCT {?s x:copy ?o; x:copy ?o} WHERE {?s x:p ?o}",
                "CONSTRUCT {_:b <urn:p> ?s; <urn:q> ?o . ?s <urn:b> _:b} WHERE {?s ?p ?o}",
                "CONSTRUCT {?s <urn:p> ?o; <urn:q> ?unbound} WHERE {?s ?p ?o}",
                "CONSTRUCT {?s ?p ?o . <urn:a> <urn:ok> ?o} WHERE {VALUES (?s ?p ?o) {(42 <urn:p> <urn:o>) (<urn:a> 42 <urn:o>) (UNDEF <urn:p> <urn:o>)}}",
                "CONSTRUCT {?s <urn:p> ?v} WHERE {?s ?p ?o BIND(STR(?o) AS ?v)}",
                "CONSTRUCT {?s ?p ?v} WHERE {?s ?p ?o BIND(<urn:constant> AS ?v)}",
                "CONSTRUCT {?s ?p ?o; <urn:q> ?o} WHERE {?s ?p ?o} ORDER BY DESC(?s) LIMIT 1 OFFSET 1",
                "CONSTRUCT {_:b <urn:p> ?v} WHERE {VALUES ?v {1 1 2}}",
                "CONSTRUCT {_:a <urn:p> _:b . _:b <urn:p> _:a} WHERE {VALUES ?v {1 2}}",
                "CONSTRUCT {?s ?p ?o} WHERE {{?s ?p ?o} UNION {?s ?p ?o}} ORDER BY ?s ?p ?o LIMIT 3",
                "CONSTRUCT {?s <urn:next> ?x} WHERE {?s <urn:p> ?o . ?o <urn:p> ?x FILTER(?s != ?x)}",
                "CONSTRUCT {?s <urn:q> ?v} WHERE {?s <urn:p> ?o OPTIONAL {?o <urn:p> ?v}}",
                "CONSTRUCT {?s <urn:has> true} WHERE {{SELECT DISTINCT ?s WHERE {?s ?p ?o} ORDER BY ?s LIMIT 1}}",
                "CONSTRUCT {?s ?p ?o} WHERE {?s ?p ?o} VALUES ?p {<urn:p>}",
                "CONSTRUCT {?s ?p ?o} WHERE {?s ?p ?o} LIMIT 0");
        for (var query : queries) {
            var actual = ModelFactory.createDefaultModel();
            try (var rows = engine.construct(QueryRequest.sparql(query, "urn:base:"),
                    new QueryBudget(8L << 20, 0, Instant.now().plusSeconds(30), () -> false));
                 var oracle = org.apache.jena.query.QueryExecutionFactory.create(query, source)) {
                rows.forEachRemaining(q -> actual.getGraph().add(org.apache.jena.graph.Triple.create(node(q.subject()), node(q.predicate()), node(q.object()))));
                var expected = oracle.execConstruct();
                assertTrue(actual.isIsomorphicWith(expected), query + "\nexpected: " + expected + "\nactual: " + actual);
            }
        }
    }
}
