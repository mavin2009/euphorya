package io.euphorya.sparql.internal.lowering;

import io.euphorya.algebra.*;
import io.euphorya.model.Term;
import org.eclipse.rdf4j.model.*;
import org.eclipse.rdf4j.query.algebra.*;
import java.util.*;

/** Extract RDF4J's construction projection without lowering it as a SELECT projection.
 * Only the solution subtree enters the relational optimizer; no library nodes escape.
 */
public final class ConstructLowering {
    public RdfConstruction lower(TupleExpr expression, String graph, boolean emptyTemplate) {
        while (expression instanceof QueryRoot || expression instanceof Reduced)
            expression = ((UnaryTupleOperator) expression).getArg();
        if (expression instanceof EmptySet)
            return new RdfConstruction(new ParsedQuery(QueryLanguage.SPARQL_11, graph,
                    new LogicalPlan.Values(Set.of(), List.of())), List.of());
        List<ProjectionElemList> projections;
        TupleExpr solutions;
        if (expression instanceof Projection p) { projections = List.of(p.getProjectionElemList()); solutions = p.getArg(); }
        else if (expression instanceof MultiProjection p) { projections = p.getProjections(); solutions = p.getArg(); }
        else throw new UnsupportedOperationException("Unsupported CONSTRUCT projection");
        var definitions = new HashMap<String, RdfConstruction.Value>();
        if (solutions instanceof Extension extension) {
            for (var element : extension.getElements()) {
                RdfConstruction.Value value = switch (element.getExpr()) {
                    case ValueConstant c -> new RdfConstruction.Value.Constant(term(c.getValue()));
                    case BNodeGenerator b when b.getNodeIdExpr() == null -> new RdfConstruction.Value.Blank(element.getName());
                    case Var v when !v.hasValue() -> new RdfConstruction.Value.Variable(v.getName());
                    default -> throw new UnsupportedOperationException("Unsupported CONSTRUCT template expression");
                };
                definitions.put(element.getName(), value);
            }
            solutions = extension.getArg();
        }
        var triples = new ArrayList<RdfConstruction.Triple>();
        for (var projection : projections) {
            var positions = new HashMap<String, RdfConstruction.Value>();
            for (var element : projection.getElements()) {
                var value = definitions.getOrDefault(element.getName(), new RdfConstruction.Value.Variable(element.getName()));
                positions.put(element.getProjectionAlias().orElse(element.getName()), value);
            }
            if (!positions.keySet().equals(Set.of("subject", "predicate", "object")))
                throw new UnsupportedOperationException("CONSTRUCT requires triple templates");
            triples.add(new RdfConstruction.Triple(positions.get("subject"), positions.get("predicate"), positions.get("object")));
        }
        if (emptyTemplate) triples.clear();
        var variables = new LinkedHashSet<String>();
        for (var triple : triples)
            for (var value : List.of(triple.subject(), triple.predicate(), triple.object()))
                if (value instanceof RdfConstruction.Value.Variable variable) variables.add(variable.name());
        // Projection preserves solution multiplicity, including the empty-binding case.
        // It lets source planning omit unused values without collapsing fresh blank-node instances.
        var plan = new LogicalPlan.Project(new SparqlLowering().lower(solutions), List.copyOf(variables));
        var input = new ParsedQuery(QueryLanguage.SPARQL_11, graph, plan);
        return new RdfConstruction(input, triples);
    }
    private static Term term(Value value) {
        if (value instanceof IRI iri) return new Term.Iri(iri.stringValue());
        if (value instanceof Literal literal) return new Term.Literal(literal.getLabel(),
                new Term.Iri(literal.getDatatype().stringValue()), literal.getLanguage());
        throw new UnsupportedOperationException("Unsupported CONSTRUCT constant");
    }
}
