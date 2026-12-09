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
            if (!simpleAbsoluteIri(value) && !URI.create(value).isAbsolute()) throw new IllegalArgumentException("Absolute IRI required");
        }
    }
    /** Allocation-free recognition of a strict, common URI grammar subset. All other
     * forms (escapes, Unicode, ports, IPv6, opaque URIs) use the JDK parser.
     * No normalization or validation bypass for stored values. */
    private static boolean simpleAbsoluteIri(String value) {
        int length=value.length(),i=0;
        if(length==0||!asciiLetter(value.charAt(i++)))return false;
        while(i<length&&value.charAt(i)!=':'){
            char c=value.charAt(i++);if(!asciiLetter(c)&&!asciiDigit(c)&&c!='+'&&c!='-'&&c!='.')return false;
        }
        if(i+3>=length||value.charAt(i)!=':'||value.charAt(i+1)!='/'||value.charAt(i+2)!='/')return false;
        i+=3;
        if(!asciiLetter(value.charAt(i))&&!asciiDigit(value.charAt(i)))return false;
        while(i<length&&value.charAt(i)!='/'){
            char c=value.charAt(i++);if(!asciiLetter(c)&&!asciiDigit(c)&&c!='.'&&c!='-')return false;
        }
        char last=value.charAt(i-1);if(!asciiLetter(last)&&!asciiDigit(last))return false;
        boolean fragment=false;
        while(i<length){
            char c=value.charAt(i++);if(asciiLetter(c)||asciiDigit(c))continue;
            if(c=='#'){if(fragment)return false;fragment=true;continue;}
            if(c=='?')continue;
            switch(c){case '/', '-', '.', '_', '~', ':', '@', '!', '$', '&', '\'', '(', ')', '*', '+', ',', ';', '=' -> {} default -> {return false;}}
        }
        return true;
    }
    private static boolean asciiLetter(char c){return c>='a'&&c<='z'||c>='A'&&c<='Z';}
    private static boolean asciiDigit(char c){return c>='0'&&c<='9';}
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
