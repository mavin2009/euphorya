package io.euphorya.algebra;

import java.util.Objects;
import java.util.Optional;

/** Explicit dispatch: never infer language from the query's first keyword.
 * Graph identifies an RDF dataset or a property graph, according to language.
 * Parameters and initial bindings will be added with their distinct semantics.
 */
public record QueryRequest(QueryLanguage language, String text, String graph, Optional<String> baseIri) {
    public QueryRequest {
        Objects.requireNonNull(language); Objects.requireNonNull(text); Objects.requireNonNull(baseIri);
        if (text.isBlank() || graph == null || graph.isBlank()) throw new IllegalArgumentException("Query and graph required");
        if (language == QueryLanguage.OPENCYPHER_9 && baseIri.isPresent())
            throw new IllegalArgumentException("Cypher has no RDF BASE IRI");
    }
    public static QueryRequest sparql(String text, String baseIri) {
        return new QueryRequest(QueryLanguage.SPARQL_11, text, "default", Optional.ofNullable(baseIri));
    }
    public static QueryRequest cypher(String text, String graph) {
        return new QueryRequest(QueryLanguage.OPENCYPHER_9, text, graph, Optional.empty());
    }
}
