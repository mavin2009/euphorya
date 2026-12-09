package io.euphorya.algebra;

import io.euphorya.model.Term;
import java.util.*;

/** Graph-valued terminal algebra: evaluate solutions, then instantiate a set of triples.
 * Blank labels are shared within one solution and fresh between solutions/executions.
 */
public record RdfConstruction(ParsedQuery input, List<Triple> template) {
    public RdfConstruction {
        Objects.requireNonNull(input); template = List.copyOf(template);
        if (input.language() != QueryLanguage.SPARQL_11) throw new IllegalArgumentException("RDF input required");
    }
    public sealed interface Value {
        record Variable(String name) implements Value {
            public Variable { new Slot.Variable(name); }
        }
        record Constant(Term term) implements Value {
            public Constant { Objects.requireNonNull(term); }
        }
        record Blank(String label) implements Value {
            public Blank { Objects.requireNonNull(label); }
        }
    }
    public record Triple(Value subject, Value predicate, Value object) {
        public Triple { Objects.requireNonNull(subject); Objects.requireNonNull(predicate); Objects.requireNonNull(object); }
    }
}
