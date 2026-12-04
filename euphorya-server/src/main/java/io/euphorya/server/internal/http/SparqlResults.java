package io.euphorya.server.internal.http;

import io.euphorya.engine.PreparedSelect;
import io.euphorya.model.*;
import io.euphorya.runtime.ResultStage;
import io.euphorya.source.QueryBudget;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Bounded SPARQL Results JSON/XML serialization; response headers are sent only after success. */
public final class SparqlResults {
    private SparqlResults() {}
    public static final class LimitExceeded extends RuntimeException {}
    public static byte[] writeBoolean(boolean value,QueryBudget budget,boolean json,int maxBytes) {
        budget.check();
        String text=json?"{\"head\":{},\"boolean\":"+value+"}"
                :"<?xml version=\"1.0\" encoding=\"UTF-8\"?><sparql xmlns=\"http://www.w3.org/2005/sparql-results#\"><head/><boolean>"+value+"</boolean></sparql>";
        byte[] bytes=text.getBytes(StandardCharsets.UTF_8);
        if(bytes.length>maxBytes)throw new LimitExceeded();
        return bytes;
    }
    public static byte[] write(PreparedSelect plan, QueryBudget budget, boolean json, int maxBytes) throws IOException {
        var columns = plan.plan().root().variables().stream().sorted().toList();
        for (var stage : plan.stages()) if (stage instanceof ResultStage.Project p) columns = p.variables();
        var bytes = new ByteArrayOutputStream(Math.min(8192, maxBytes)) {
            @Override public synchronized void write(int b) { if (count >= maxBytes) throw new LimitExceeded(); super.write(b); }
            @Override public synchronized void write(byte[] b, int off, int len) {
                if (len > maxBytes - count) throw new LimitExceeded(); super.write(b, off, len);
            }
        };
        var blanks = new HashMap<Term.BlankNode,String>();
        try (var writer = new OutputStreamWriter(bytes, StandardCharsets.UTF_8); var rows = plan.execute(budget)) {
            if (json) {
                writer.write("{\"head\":{\"vars\":["); boolean first = true;
                for (var column : columns) { if (!first) writer.write(','); string(writer, column, true); first = false; }
                writer.write("]},\"results\":{\"bindings\":[");
            } else {
                writer.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?><sparql xmlns=\"http://www.w3.org/2005/sparql-results#\"><head>");
                for (var column : columns) { writer.write("<variable name=\""); escape(writer, column, false); writer.write("\"/>"); }
                writer.write("</head><results>");
            }
            boolean firstRow = true;
            while (rows.hasNext()) {
                budget.check(); var row = rows.next();
                if (json) { if (!firstRow) writer.write(','); writer.write('{'); } else writer.write("<result>");
                firstRow = false; boolean firstBinding = true;
                for (var column : columns) {
                    var value = row.values().get(column); if (value == null) continue;
                    if (!(value instanceof Term term)) throw new IllegalStateException("Expected RDF term");
                    if (json) {
                        if (!firstBinding) writer.write(','); string(writer, column, true); writer.write(':');
                    } else { writer.write("<binding name=\""); escape(writer, column, false); writer.write("\">"); }
                    firstBinding = false;
                    String type, lexical, datatype = null, language = null;
                    switch (term) {
                        case Term.Iri iri -> { type = "uri"; lexical = iri.value(); }
                        case Term.BlankNode blank -> { type = "bnode"; lexical = blanks.computeIfAbsent(blank, k -> "b" + blanks.size()); }
                        case Term.Literal literal -> {
                            type = "literal"; lexical = literal.lexical();
                            if (literal.language().isPresent()) language = literal.language().get(); else datatype = literal.datatype().value();
                        }
                    }
                    if (json) {
                        writer.write("{\"type\":"); string(writer, type, true); writer.write(",\"value\":"); string(writer, lexical, true);
                        if (datatype != null) { writer.write(",\"datatype\":"); string(writer, datatype, true); }
                        if (language != null) { writer.write(",\"xml:lang\":"); string(writer, language, true); }
                        writer.write('}');
                    } else {
                        writer.write('<'); writer.write(type);
                        if (datatype != null) { writer.write(" datatype=\""); escape(writer, datatype, false); writer.write('"'); }
                        if (language != null) { writer.write(" xml:lang=\""); escape(writer, language, false); writer.write('"'); }
                        writer.write('>'); escape(writer, lexical, false); writer.write("</" + type + "></binding>");
                    }
                }
                writer.write(json ? "}" : "</result>");
            }
            writer.write(json ? "]}}" : "</results></sparql>"); budget.check();
        }
        return bytes.toByteArray();
    }
    private static void string(Writer writer, String value, boolean json) throws IOException {
        writer.write('"'); escape(writer, value, json); writer.write('"');
    }
    private static void escape(Writer w, String text, boolean json) throws IOException {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (json) {
                switch (c) {
                    case '"' -> w.write("\\\""); case '\\' -> w.write("\\\\");
                    default -> { if (c < 32) w.write(String.format("\\u%04x", (int)c)); else w.write(c); }
                }
            } else {
                switch (c) {
                    case '&' -> w.write("&amp;"); case '<' -> w.write("&lt;"); case '>' -> w.write("&gt;"); case '"' -> w.write("&quot;");
                    case '\r' -> w.write("&#13;"); case '\n' -> w.write("&#10;"); case '\t' -> w.write("&#9;");
                    default -> {
                        if (c < 32 || c == 0xfffe || c == 0xffff) throw new UnsupportedOperationException("RDF value cannot be represented in XML 1.0; use JSON");
                        w.write(c);
                    }
                }
            }
        }
    }
}
