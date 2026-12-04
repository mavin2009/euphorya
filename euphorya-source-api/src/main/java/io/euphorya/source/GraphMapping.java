package io.euphorya.source;

import io.euphorya.algebra.GraphScope;
import io.euphorya.model.Term;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** Declarative virtual graph; persisted mappings contain no copied source rows.
 * Null mapped term cells suppress their triples. Identity columns must be non-null and stable.
 */
public record GraphMapping(String id, String sourceId, String relation, GraphScope graph,
                           TermMap subject, List<Property> properties, List<String> identityColumns) implements VirtualGraphMapping {
    public GraphMapping {
        Objects.requireNonNull(id); Objects.requireNonNull(sourceId); Objects.requireNonNull(relation);
        Objects.requireNonNull(graph); Objects.requireNonNull(subject);
        properties = List.copyOf(properties); identityColumns = List.copyOf(identityColumns);
        if (identityColumns.isEmpty()) throw new IllegalArgumentException("Declare row identity explicitly");
    }
    public sealed interface TermMap {
        record IriColumn(String column) implements TermMap { public IriColumn { Objects.requireNonNull(column); } }
        /** Reversible typed key tuple; supports arbitrary column names and compound identities. */
        record KeyIri(String prefix, List<String> columns) implements TermMap {
            public KeyIri {
                Objects.requireNonNull(prefix); columns = List.copyOf(columns);
                if (!java.net.URI.create(prefix).isAbsolute() || columns.isEmpty())
                    throw new IllegalArgumentException("Absolute key IRI prefix and columns required");
            }
        }
        record Constant(Term value) implements TermMap { public Constant { Objects.requireNonNull(value); } }
        /** IRI template placeholders are percent-encoded per mapping rules. */
        record IriTemplate(String template) implements TermMap { public IriTemplate { Objects.requireNonNull(template); } }
        record LiteralColumn(String column, Term.Iri datatype, Optional<String> language) implements TermMap {
            public LiteralColumn { Objects.requireNonNull(column); Objects.requireNonNull(datatype); Objects.requireNonNull(language); }
        }
    }
    public record Property(Term.Iri predicate, TermMap object) {
        public Property { Objects.requireNonNull(predicate); Objects.requireNonNull(object); }
    }
}
