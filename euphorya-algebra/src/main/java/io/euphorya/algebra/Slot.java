package io.euphorya.algebra;

import io.euphorya.model.Term;
import java.util.Objects;

public sealed interface Slot {
    record Variable(String name) implements Slot {
        public Variable { if (name == null || name.isBlank()) throw new IllegalArgumentException("Variable name required"); }
    }
    record Constant(Term term) implements Slot {
        public Constant { Objects.requireNonNull(term); }
    }
}
