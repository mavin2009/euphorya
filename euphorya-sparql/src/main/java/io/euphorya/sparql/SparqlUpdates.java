package io.euphorya.sparql;

import io.euphorya.model.*;
import io.euphorya.rdf.io.RdfDocuments;
import org.eclipse.rdf4j.query.parser.*;
import org.eclipse.rdf4j.query.algebra.*;
import org.eclipse.rdf4j.query.MalformedQueryException;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Bounded lowering of INSERT DATA and DELETE DATA; no library evaluator or remote LOAD. */
public final class SparqlUpdates {
    private SparqlUpdates() {}
    private static ParsedOperation operation(String text, String base) {
        if (text.length() > 65536) throw new IllegalArgumentException("Operation text exceeds 65536 characters");
        try { return QueryParserUtil.parseOperation(org.eclipse.rdf4j.query.QueryLanguage.SPARQL, text, base); }
        catch (MalformedQueryException failure) { throw new IllegalArgumentException("Malformed SPARQL operation", failure); }
    }
    public static boolean isUpdate(String text, String base) { return operation(text, base) instanceof ParsedUpdate; }
    public static List<RdfChange> parse(String text, String base, long maxBytes, int maxQuads, Runnable check) {
        check.run();
        if (text.length() > 65536) throw new IllegalArgumentException("Update text exceeds 65536 characters");
        if (!(operation(text, base) instanceof ParsedUpdate update)) throw new IllegalArgumentException("SPARQL Update required");
        var changes = new ArrayList<RdfChange>(); int count = 0; long bytes = 0;
        for (var expression : update.getUpdateExprs()) {
            check.run(); boolean insert; String block;
            if (expression instanceof InsertData data) { insert = true; block = data.getDataBlock(); }
            else if (expression instanceof DeleteData data) { insert = false; block = data.getDataBlock(); }
            else throw new UnsupportedOperationException("Only INSERT DATA and DELETE DATA updates are supported");
            var quads = RdfDocuments.parse(block.getBytes(StandardCharsets.UTF_8), "trig", base, maxBytes, maxQuads, check);
            for (var quad : quads) {
                bytes += 512L + 2L * quad.toString().length();
                if (++count > maxQuads || bytes > maxBytes) throw new RdfDocuments.LimitExceeded();
                if (!insert && (quad.subject() instanceof Term.BlankNode || quad.object() instanceof Term.BlankNode || quad.graph().filter(Term.BlankNode.class::isInstance).isPresent()))
                    throw new IllegalArgumentException("DELETE DATA cannot contain blank nodes");
            }
            changes.add(insert ? RdfChange.add(quads) : RdfChange.remove(quads));
        }
        check.run(); return List.copyOf(changes);
    }
}
