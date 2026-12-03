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
        try { operation = QueryParserUtil.parseOperation(org.eclipse.rdf4j.query.QueryLanguage.SPARQL, sparql, baseIri); }
        catch (MalformedQueryException failure) { throw new IllegalArgumentException("Malformed SPARQL query", failure); }
        if (!(operation instanceof ParsedTupleQuery parsed)) throw unsupported("Only SELECT queries are supported");
        if (parsed.getDataset() != null) throw unsupported("FROM/FROM NAMED dataset lowering");
        return new io.euphorya.sparql.internal.lowering.SparqlLowering().lower(parsed.getTupleExpr());
    }
    private UnsupportedOperationException unsupported(String feature) {
        return new UnsupportedOperationException("Not implemented: "+feature+"; see README.md#supported-scope");
    }
}
