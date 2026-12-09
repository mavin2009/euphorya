package io.euphorya.sparql.internal.syntax;

import org.eclipse.rdf4j.query.parser.sparql.ast.*;
import java.io.StringReader;
import java.util.*;
import static org.eclipse.rdf4j.query.parser.sparql.ast.SyntaxTreeBuilderConstants.*;

/** Normalize CONSTRUCT at the lexer boundary, retaining parser validation.
 * RDF4J's shorthand reuses matched blank nodes and rejects repeated variables.
 * It also rejects a template blank label reused in WHERE, although their scopes differ.
 * Expanding shorthand and alpha-renaming template labels repairs both without touching
 * literals, IRIs, variable names, or the solution pattern's blank-node scopes.
 */
public final class ConstructSyntax {
    private ConstructSyntax() {}
    public static String normalize(String text) {
        var lexer = new SyntaxTreeBuilderTokenManager(new JavaCharStream(new StringReader(text)));
        var tokens = new ArrayList<Token>();
        int construct = -1;
        try {
            while (true) {
                var token = lexer.getNextToken();
                if (token.kind == EOF) break;
                if (construct < 0) {
                    switch (token.kind) {
                        case SELECT, ASK, DESCRIBE, INSERT, DELETE, LOAD, CLEAR, CREATE, DROP, COPY, MOVE, ADD, WITH -> { return text; }
                        case CONSTRUCT -> construct = tokens.size();
                        default -> { }
                    }
                }
                tokens.add(token);
            }
        } catch (TokenMgrError failure) { return text; } // The parser owns syntax errors.
        if (construct < 0 || construct + 1 >= tokens.size()) return text;
        int start = construct + 1;
        boolean shorthand = tokens.get(start).kind == WHERE;
        if (shorthand) start++;
        if (start >= tokens.size() || tokens.get(start).kind != LBRACE) return text;
        int end = start, depth = 0;
        do {
            int kind = tokens.get(end).kind;
            if (kind == LBRACE) depth++;
            else if (kind == RBRACE) depth--;
            end++;
        } while (depth > 0 && end < tokens.size());
        if (depth != 0) return text;
        var reserved = new HashSet<String>();
        for (var token : tokens) if (token.kind == BLANK_NODE_LABEL) reserved.add(token.image);
        var labels = new HashMap<String, String>(); int next = 0;
        for (int i = start; i < end; i++) {
            var token = tokens.get(i);
            if (token.kind == BLANK_NODE_LABEL && !labels.containsKey(token.image)) {
                String fresh;
                do { fresh = "_:euphorya_construct_" + next++; } while (!reserved.add(fresh));
                labels.put(token.image, fresh);
            }
        }
        if (!shorthand && labels.isEmpty()) return text;
        var normalized = new StringBuilder(text.length() * 2);
        append(normalized, tokens, 0, construct + 1, Map.of());
        append(normalized, tokens, start, end, labels);
        if (shorthand) {
            normalized.append("WHERE ");
            append(normalized, tokens, start, end, Map.of());
        }
        append(normalized, tokens, end, tokens.size(), Map.of());
        return normalized.toString();
    }
    private static void append(StringBuilder out, List<Token> tokens, int start, int end, Map<String, String> labels) {
        for (int i = start; i < end; i++) {
            var token = tokens.get(i);
            out.append(token.kind == BLANK_NODE_LABEL ? labels.getOrDefault(token.image, token.image) : token.image).append(' ');
        }
    }
}
