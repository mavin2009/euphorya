package io.euphorya.model;

import java.util.*;

/** Owned mutation description. A request's list is applied atomically and in order. */
public record RdfChange(Kind kind, Optional<Term.Iri> graph, List<Quad> quads, Optional<Term.Iri> sourceGraph, boolean silent) {
    public enum Kind { ADD, REMOVE, MERGE_GRAPH, REPLACE_GRAPH, DROP_GRAPH, CREATE_GRAPH, COPY_GRAPH, MOVE_GRAPH, ADD_GRAPH, CLEAR_GRAPH, CLEAR_NAMED, CLEAR_ALL, DROP_NAMED, DROP_ALL }
    public RdfChange(Kind kind,Optional<Term.Iri> graph,List<Quad> quads) {this(kind,graph,quads,Optional.empty(),false);}
    public RdfChange { Objects.requireNonNull(sourceGraph); Objects.requireNonNull(kind); Objects.requireNonNull(graph); quads = List.copyOf(quads); }
    public static RdfChange add(List<Quad> quads) { return new RdfChange(Kind.ADD, Optional.empty(), quads); }
    public static RdfChange remove(List<Quad> quads) { return new RdfChange(Kind.REMOVE, Optional.empty(), quads); }
}
