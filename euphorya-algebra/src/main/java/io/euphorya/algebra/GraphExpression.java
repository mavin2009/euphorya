package io.euphorya.algebra;

import java.util.Objects;

/** Cypher expression seed. Missing properties evaluate to Cypher null, not RDF UNBOUND. */
public sealed interface GraphExpression {
    record Variable(String name) implements GraphExpression {
        public Variable { Objects.requireNonNull(name); }
    }
    record Property(GraphExpression owner, String key) implements GraphExpression {
        public Property { Objects.requireNonNull(owner); Objects.requireNonNull(key); }
    }
}
