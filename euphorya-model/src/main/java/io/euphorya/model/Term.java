package io.euphorya.model;

import java.net.URI;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/** RDF term identity; numeric value equality belongs to expression evaluation. */
public sealed interface Term extends QueryValue {
    record Iri(String value) implements Term {
        public Iri {
            Objects.requireNonNull(value);
            if (!URI.create(value).isAbsolute()) throw new IllegalArgumentException("Absolute IRI required");
        }
    }
    record BlankNode(String scope, String label) implements Term {
        public BlankNode { Objects.requireNonNull(scope); Objects.requireNonNull(label); }
    }
    record Literal(String lexical, Iri datatype, Optional<String> language) implements Term {
        public Literal {
            Objects.requireNonNull(lexical); Objects.requireNonNull(datatype);
            language = Objects.requireNonNull(language).map(s -> s.toLowerCase(Locale.ROOT));
            if (language.isPresent() && (language.get().isBlank() ||
                    !datatype.value().equals("http://www.w3.org/1999/02/22-rdf-syntax-ns#langString")))
                throw new IllegalArgumentException("Language literals require rdf:langString and a tag");
            if (language.isEmpty() && datatype.value().equals("http://www.w3.org/1999/02/22-rdf-syntax-ns#langString"))
                throw new IllegalArgumentException("rdf:langString requires a language tag");
        }
    }
}
