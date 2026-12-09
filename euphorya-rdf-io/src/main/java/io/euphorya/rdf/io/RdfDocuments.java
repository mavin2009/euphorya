package io.euphorya.rdf.io;

import io.euphorya.model.*;
import org.eclipse.rdf4j.model.*;
import org.eclipse.rdf4j.model.impl.SimpleValueFactory;
import org.eclipse.rdf4j.rio.*;
import org.eclipse.rdf4j.rio.helpers.AbstractRDFHandler;
import org.eclipse.rdf4j.rio.helpers.XMLParserSettings;
import java.io.*;
import java.util.*;

/** Syntax-only RDF adapter. Never fetches a remote URL or evaluates a query. */
public final class RdfDocuments {
    private RdfDocuments() {}
    public static final class LimitExceeded extends RuntimeException {}
    private static RDFFormat format(String name) {
        return switch (name.toLowerCase(Locale.ROOT).replace("-", "").replace("/", "").replace(" ", "")) {
            case "ntriples", "applicationntriples", "textplain" -> RDFFormat.NTRIPLES;
            case "nquads", "applicationnquads" -> RDFFormat.NQUADS;
            case "turtle", "textturtle", "applicationxturtle" -> RDFFormat.TURTLE;
            case "trig", "applicationtrig" -> RDFFormat.TRIG;
            case "rdfxml", "applicationrdf+xml", "applicationxml", "textxml" -> RDFFormat.RDFXML;
            default -> throw new UnsupportedOperationException("Unsupported RDF format");
        };
    }
    public static String mediaType(String name) { return format(name).getDefaultMIMEType(); }
    public static List<Quad> parse(byte[] bytes, String format, String base, long maxBytes, int maxQuads, Runnable check) {
        check.run(); if (bytes.length > maxBytes) throw new LimitExceeded();
        var result = new ArrayList<Quad>(); var scope = UUID.randomUUID().toString(); long[] retained = {0};
        var parser = Rio.createParser(format(format));
        parser.getParserConfig().set(XMLParserSettings.DISALLOW_DOCTYPE_DECL, true);
        parser.getParserConfig().set(XMLParserSettings.LOAD_EXTERNAL_DTD, false);
        parser.getParserConfig().set(XMLParserSettings.EXTERNAL_GENERAL_ENTITIES, false);
        parser.getParserConfig().set(XMLParserSettings.EXTERNAL_PARAMETER_ENTITIES, false);
        parser.setRDFHandler(new AbstractRDFHandler() {
            public void handleStatement(Statement statement) {
                check.run();
                var quad = new Quad(Optional.ofNullable(statement.getContext()).map(v -> term(v, scope)),
                        term(statement.getSubject(), scope), (Term.Iri)term(statement.getPredicate(), scope), term(statement.getObject(), scope));
                retained[0] += 512L + 2L * quad.toString().length();
                if (result.size() >= maxQuads || retained[0] > maxBytes) throw new LimitExceeded();
                result.add(quad);
            }
        });
        try { parser.parse(new ByteArrayInputStream(bytes), base); }
        catch (IOException | RDFParseException failure) { throw new IllegalArgumentException("Malformed RDF document", failure); }
        check.run(); return List.copyOf(result);
    }
    private static Term term(Value value, String scope) {
        if (value instanceof IRI iri) return new Term.Iri(iri.stringValue());
        if (value instanceof BNode blank) return new Term.BlankNode(scope, blank.getID());
        if (value instanceof Literal literal) return new Term.Literal(literal.getLabel(), new Term.Iri(literal.getDatatype().stringValue()), literal.getLanguage());
        throw new UnsupportedOperationException("RDF-star terms are not supported");
    }
    public static byte[] write(List<Quad> quads, String format, int maxBytes, Runnable check) {
        return write(quads.iterator(), format, maxBytes, check);
    }
    /** Consumes lazily; the caller owns and closes any source cursor. */
    public static byte[] write(Iterator<Quad> quads, String format, int maxBytes, Runnable check) {
        if (maxBytes <= 0) throw new IllegalArgumentException("Positive response byte limit required");
        check.run();
        var out = new ByteArrayOutputStream() {
            public synchronized void write(int b) { if (count == maxBytes) throw new LimitExceeded(); super.write(b); }
            public synchronized void write(byte[] b, int off, int len) { if (len > maxBytes-count) throw new LimitExceeded(); super.write(b,off,len); }
        };
        var writer = Rio.createWriter(format(format), out); var blanks = new HashMap<Term.BlankNode,BNode>();
        var vf = SimpleValueFactory.getInstance(); writer.startRDF();
        while (quads.hasNext()) {
            check.run(); var quad = quads.next();
            Resource graph = quad.graph().map(t -> (Resource)value(t, blanks)).orElse(null);
            writer.handleStatement(vf.createStatement((Resource)value(quad.subject(), blanks), (IRI)value(quad.predicate(), blanks), value(quad.object(), blanks), graph));
        }
        writer.endRDF(); check.run(); return out.toByteArray();
    }
    private static Value value(Term term, Map<Term.BlankNode,BNode> blanks) {
        var vf = SimpleValueFactory.getInstance();
        return switch (term) {
            case Term.Iri iri -> vf.createIRI(iri.value());
            case Term.BlankNode blank -> blanks.computeIfAbsent(blank, k -> vf.createBNode("b" + blanks.size()));
            case Term.Literal literal -> literal.language().isPresent() ? vf.createLiteral(literal.lexical(), literal.language().get())
                    : vf.createLiteral(literal.lexical(), vf.createIRI(literal.datatype().value()));
        };
    }
}
