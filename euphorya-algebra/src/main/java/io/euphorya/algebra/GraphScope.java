package io.euphorya.algebra;

import java.util.Objects;

/** Default graph is distinct from every named graph, including an unbound GRAPH variable. */
public sealed interface GraphScope {
    record Default() implements GraphScope {}
    record Named(Slot name) implements GraphScope {
        public Named { Objects.requireNonNull(name); }
    }
}
