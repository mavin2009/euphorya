package io.euphorya.sparql;

import io.euphorya.model.*;
import io.euphorya.rdf.io.RdfDocuments;
import org.eclipse.rdf4j.query.parser.*;
import org.eclipse.rdf4j.query.algebra.*;
import org.eclipse.rdf4j.query.MalformedQueryException;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Bounded lowering of data and graph-transfer updates; no library evaluator or remote LOAD. */
public final class SparqlUpdates {
    private SparqlUpdates() {}
    private static Optional<Term.Iri> graph(ValueConstant graph) {
        if(graph==null)return Optional.empty();
        if(!(graph.getValue() instanceof org.eclipse.rdf4j.model.IRI iri))throw new IllegalArgumentException("IRI graph required");
        return Optional.of(new Term.Iri(iri.stringValue()));
    }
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
        // RDF4J's algebra intentionally collapses CLEAR and DROP; retain their syntax-level distinction.
        List<org.eclipse.rdf4j.query.parser.sparql.ast.ASTUpdate> syntax;
        try {
            syntax=org.eclipse.rdf4j.query.parser.sparql.ast.SyntaxTreeBuilder.parseUpdateSequence(text)
                    .getUpdateContainers().stream().map(org.eclipse.rdf4j.query.parser.sparql.ast.ASTUpdateContainer::getUpdate)
                    .filter(Objects::nonNull).toList();
        } catch(org.eclipse.rdf4j.query.parser.sparql.ast.ParseException|org.eclipse.rdf4j.query.parser.sparql.ast.TokenMgrError failure){
            throw new IllegalArgumentException("Malformed SPARQL update",failure);
        }
        if(syntax.size()!=update.getUpdateExprs().size())throw new UnsupportedOperationException("Unsupported update expansion");
        var changes = new ArrayList<RdfChange>(); int count = 0, operationIndex=0; long bytes = 0;
        for (var expression : update.getUpdateExprs()) {
            check.run(); boolean insert; String block;var syntaxOperation=syntax.get(operationIndex++);
            if(expression instanceof Clear clear){
                boolean drop=syntaxOperation instanceof org.eclipse.rdf4j.query.parser.sparql.ast.ASTDrop;
                if(!drop&&!(syntaxOperation instanceof org.eclipse.rdf4j.query.parser.sparql.ast.ASTClear))
                    throw new UnsupportedOperationException("Unknown clear operation");
                var kind=clear.getGraph()!=null||clear.getScope()==StatementPattern.Scope.DEFAULT_CONTEXTS
                        ?(drop?RdfChange.Kind.DROP_GRAPH:RdfChange.Kind.CLEAR_GRAPH)
                        :clear.getScope()==StatementPattern.Scope.NAMED_CONTEXTS
                        ?(drop?RdfChange.Kind.DROP_NAMED:RdfChange.Kind.CLEAR_NAMED)
                        :(drop?RdfChange.Kind.DROP_ALL:RdfChange.Kind.CLEAR_ALL);
                changes.add(new RdfChange(kind,graph(clear.getGraph()),List.of(),Optional.empty(),clear.isSilent()));continue;
            }
            if(expression instanceof Create c){changes.add(new RdfChange(RdfChange.Kind.CREATE_GRAPH,graph(c.getGraph()),List.of(),Optional.empty(),c.isSilent()));continue;}
            if(expression instanceof Copy c){changes.add(new RdfChange(RdfChange.Kind.COPY_GRAPH,graph(c.getDestinationGraph()),List.of(),graph(c.getSourceGraph()),c.isSilent()));continue;}
            if(expression instanceof Move m){changes.add(new RdfChange(RdfChange.Kind.MOVE_GRAPH,graph(m.getDestinationGraph()),List.of(),graph(m.getSourceGraph()),m.isSilent()));continue;}
            if(expression instanceof Add a){changes.add(new RdfChange(RdfChange.Kind.ADD_GRAPH,graph(a.getDestinationGraph()),List.of(),graph(a.getSourceGraph()),a.isSilent()));continue;}
            if (expression instanceof InsertData data) { insert = true; block = data.getDataBlock(); }
            else if (expression instanceof DeleteData data) { insert = false; block = data.getDataBlock(); }
            else throw new UnsupportedOperationException("Supported updates: INSERT DATA, DELETE DATA, CREATE, COPY, MOVE, ADD, CLEAR and DROP");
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
