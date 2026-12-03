package io.euphorya.model;

import java.util.*;

/** Owned mutation description. A request's list is applied atomically and in order. */
public record RdfChange(Kind kind, Optional<Term.Iri> graph, List<Quad> quads) {
    public enum Kind { ADD, REMOVE, MERGE_GRAPH, REPLACE_GRAPH, DROP_GRAPH }
    public RdfChange { Objects.requireNonNull(kind); Objects.requireNonNull(graph); quads = List.copyOf(quads); }
    public static RdfChange add(List<Quad> quads) { return new RdfChange(Kind.ADD, Optional.empty(), quads); }
    public static RdfChange remove(List<Quad> quads) { return new RdfChange(Kind.REMOVE, Optional.empty(), quads); }
}
