package io.euphorya.cypher;
import io.euphorya.cypher.internal.lowering.CypherLowering;

import io.euphorya.algebra.*;
import io.euphorya.cypher.parser.CypherLexer;
import io.euphorya.cypher.parser.CypherParser;
import org.antlr.v4.runtime.*;

/** openCypher M23 grammar generates Java; only the explicit lowering subset is accepted. */
public final class CypherFrontend implements QueryFrontend {
    public PropertyGraphConstruction parseGraph(QueryRequest request) {
        return new PropertyGraphConstruction(parse(request));
    }
    @Override public QueryLanguage language() { return QueryLanguage.OPENCYPHER_9; }
    @Override public ParsedQuery parse(QueryRequest request) {
        if (request.language() != language()) throw new IllegalArgumentException("Cypher frontend requires Cypher request");
        var errors = new BaseErrorListener() {
            @Override public void syntaxError(Recognizer<?, ?> recognizer, Object symbol, int line,
                                              int column, String message, RecognitionException cause) {
                throw new IllegalArgumentException("Cypher syntax at " + line + ":" + (column + 1) + ": " + message, cause);
            }
        };
        var lexer = new CypherLexer(CharStreams.fromString(request.text()));
        lexer.removeErrorListeners(); lexer.addErrorListener(errors);
        var parser = new CypherParser(new CommonTokenStream(lexer));
        parser.removeErrorListeners(); parser.addErrorListener(errors);
        return new ParsedQuery(language(), request.graph(), new CypherLowering().lower(parser.oC_Cypher()));
    }
}
