package io.euphorya.sparql;

import io.euphorya.algebra.GraphScope;
import io.euphorya.algebra.LogicalPlan;
import io.euphorya.algebra.Slot;
import io.euphorya.algebra.QueryFrontend;
import io.euphorya.algebra.QueryLanguage;
import io.euphorya.algebra.QueryRequest;
import io.euphorya.algebra.ParsedQuery;
import io.euphorya.model.Term;
import org.eclipse.rdf4j.model.*;
import org.eclipse.rdf4j.query.algebra.*;
import org.eclipse.rdf4j.query.parser.ParsedTupleQuery;
import org.eclipse.rdf4j.query.parser.QueryParserUtil;
import org.eclipse.rdf4j.query.parser.ParsedOperation;
import org.eclipse.rdf4j.query.MalformedQueryException;

/** Library syntax parser; lowering and all subsequent semantics belong to Euphorya. */
public final class SparqlFrontend implements QueryFrontend {
    @Override public QueryLanguage language() { return QueryLanguage.SPARQL_11; }
    @Override public ParsedQuery parse(QueryRequest request) {
        if (request.language() != language()) throw new IllegalArgumentException("SPARQL frontend requires SPARQL request");
        return new ParsedQuery(language(), request.graph(), parse(request.text(), request.baseIri().orElse(null)));
    }
    public LogicalPlan parse(String sparql, String baseIri) {
        ParsedOperation operation;
        try { operation = io.euphorya.sparql.internal.syntax.QuerySyntax.parse(sparql,baseIri); }
        catch (MalformedQueryException failure) { throw new IllegalArgumentException("Malformed SPARQL query", failure); }
        if (!(operation instanceof ParsedTupleQuery parsed)) throw unsupported("SELECT required by the tabular API; use parseConstruct or parseAsk for other result forms");
        if (parsed.getDataset() != null) throw unsupported("FROM/FROM NAMED dataset lowering");
        return new io.euphorya.sparql.internal.lowering.SparqlLowering().lower(parsed.getTupleExpr());
    }
    /** Query form detection uses the syntax parser, including PREFIX/BASE and comments. */
    public static boolean isAsk(String text,String baseIri) {
        try { return io.euphorya.sparql.internal.syntax.QuerySyntax.parse(text,baseIri)
                instanceof org.eclipse.rdf4j.query.parser.ParsedBooleanQuery; }
        catch(MalformedQueryException failure){throw new IllegalArgumentException("Malformed SPARQL query",failure);}
    }
    public ParsedQuery parseAsk(QueryRequest request) {
        if(request.language()!=language())throw new IllegalArgumentException("SPARQL request required");
        ParsedOperation operation;
        try {operation=io.euphorya.sparql.internal.syntax.QuerySyntax.parse(request.text(),request.baseIri().orElse(null));}
        catch(MalformedQueryException failure){throw new IllegalArgumentException("Malformed SPARQL query",failure);}
        if(!(operation instanceof org.eclipse.rdf4j.query.parser.ParsedBooleanQuery parsed))
            throw new IllegalArgumentException("ASK query required");
        if(parsed.getDataset()!=null)throw unsupported("FROM/FROM NAMED dataset lowering");
        var plan=new io.euphorya.sparql.internal.lowering.SparqlLowering().lower(parsed.getTupleExpr());
        return new ParsedQuery(language(),request.graph(),new LogicalPlan.Slice(plan,0,1));
    }
    /** Lexical form detection also preserves an explicitly empty template: RDF4J otherwise
     * treats CONSTRUCT {} as the WHERE shorthand. Tokens keep comments/strings/IRIs opaque. */
    public static boolean isConstruct(String text, String baseIri) { return constructForm(text) != 0; }
    private static int constructForm(String text) {
        var lexer = new org.eclipse.rdf4j.query.parser.sparql.ast.SyntaxTreeBuilderTokenManager(
                new org.eclipse.rdf4j.query.parser.sparql.ast.JavaCharStream(new java.io.StringReader(text)));
        try {
            while (true) {
                var token = lexer.getNextToken();
                if (token.kind == org.eclipse.rdf4j.query.parser.sparql.ast.SyntaxTreeBuilderConstants.EOF) return 0;
                if (token.kind == org.eclipse.rdf4j.query.parser.sparql.ast.SyntaxTreeBuilderConstants.CONSTRUCT) {
                    var next = lexer.getNextToken();
                    return next.kind == org.eclipse.rdf4j.query.parser.sparql.ast.SyntaxTreeBuilderConstants.LBRACE
                            && lexer.getNextToken().kind == org.eclipse.rdf4j.query.parser.sparql.ast.SyntaxTreeBuilderConstants.RBRACE ? 2 : 1;
                }
            }
        } catch (org.eclipse.rdf4j.query.parser.sparql.ast.TokenMgrError failure) {
            throw new IllegalArgumentException("Malformed SPARQL query", failure);
        }
    }
    public io.euphorya.algebra.RdfConstruction parseConstruct(QueryRequest request) {
        if (request.language() != language()) throw new IllegalArgumentException("SPARQL request required");
        int form = constructForm(request.text());
        if (form == 0) throw new IllegalArgumentException("CONSTRUCT query required");
        ParsedOperation operation;
        try { operation = io.euphorya.sparql.internal.syntax.QuerySyntax.parse(request.text(), request.baseIri().orElse(null)); }
        catch (MalformedQueryException failure) { throw new IllegalArgumentException("Malformed SPARQL query", failure); }
        if (!(operation instanceof org.eclipse.rdf4j.query.parser.ParsedGraphQuery parsed))
            throw new IllegalArgumentException("CONSTRUCT query required");
        if (parsed.getDataset() != null) throw unsupported("FROM/FROM NAMED dataset lowering");
        return new io.euphorya.sparql.internal.lowering.ConstructLowering().lower(parsed.getTupleExpr(), request.graph(), form == 2);
    }
    private UnsupportedOperationException unsupported(String feature) {
        return new UnsupportedOperationException("Not implemented: "+feature+"; see README.md#supported-scope");
    }
}
