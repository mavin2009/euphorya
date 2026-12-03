package io.euphorya.model;

import java.util.Objects;
import java.util.Optional;

/** RDF 1.1 quad: empty graph denotes the default graph, never a union of named graphs. */
public record Quad(Optional<Term> graph, Term subject, Term.Iri predicate, Term object) {
    public Quad {
        Objects.requireNonNull(graph); Objects.requireNonNull(subject); Objects.requireNonNull(predicate); Objects.requireNonNull(object);
        if (subject instanceof Term.Literal || graph.filter(Term.Literal.class::isInstance).isPresent())
            throw new IllegalArgumentException("Subjects/graph names must be RDF resources");
    }
    public static Quad triple(Term subject, Term.Iri predicate, Term object) { return new Quad(Optional.empty(), subject, predicate, object); }
}
