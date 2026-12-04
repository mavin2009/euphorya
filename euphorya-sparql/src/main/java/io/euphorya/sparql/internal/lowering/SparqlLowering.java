package io.euphorya.sparql.internal.lowering;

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
import org.eclipse.rdf4j.query.parser.sparql.SPARQLParser;

/** Owned SPARQL lowering, isolated from the frontend request boundary. */
public final class SparqlLowering {
    public LogicalPlan lower(TupleExpr expression) {
        return switch (expression) {
            case QueryRoot root -> lower(root.getArg());
            case StatementPattern pattern -> {
                GraphScope graph = pattern.getScope() == StatementPattern.Scope.DEFAULT_CONTEXTS
                        ? new GraphScope.Default() : new GraphScope.Named(slot(pattern.getContextVar()));
                yield new LogicalPlan.Match(graph, slot(pattern.getSubjectVar()), slot(pattern.getPredicateVar()), slot(pattern.getObjectVar()));
            }
            case Difference minus -> new LogicalPlan.Minus(lower(minus.getLeftArg()),lower(minus.getRightArg()));
            case Union union -> new LogicalPlan.Union(lower(union.getLeftArg()),lower(union.getRightArg()));
            case BindingSetAssignment values -> {
                var rows=new java.util.ArrayList<io.euphorya.model.QueryRow>();
                for(var bindings:values.getBindingSets()){
                    if(rows.size()>=4096)throw new IllegalArgumentException("VALUES exceeds 4096 rows");
                    var row=new java.util.HashMap<String,io.euphorya.model.QueryValue>();
                    for(var binding:bindings)row.put(binding.getName(),term(binding.getValue()));
                    rows.add(new io.euphorya.model.QueryRow(row));
                }
                yield new LogicalPlan.Values(values.getBindingNames(),rows);
            }
            case EmptySet ignored -> new LogicalPlan.Values(java.util.Set.of(),java.util.List.of());
            case Join join -> new LogicalPlan.Join(lower(join.getLeftArg()), lower(join.getRightArg()));
            case LeftJoin join -> {
                yield new LogicalPlan.LeftJoin(lower(join.getLeftArg()),lower(join.getRightArg()),
                        join.hasCondition()?java.util.Optional.of(new ExpressionLowering().lower(join.getCondition())):java.util.Optional.empty());
            }
            case Filter filter -> {
                var input=lower(filter.getArg());var folded=repeatedVariable(filter,input);
                yield folded!=null?folded:new LogicalPlan.Filter(input,new ExpressionLowering().lower(filter.getCondition()));
            }
            case Extension extension -> {
                LogicalPlan input=lower(extension.getArg());
                for(var element:extension.getElements())input=new LogicalPlan.Extend(input,element.getName(),new ExpressionLowering().lower(element.getExpr()));
                yield input;
            }
            case Projection projection -> {
                LogicalPlan input=lower(projection.getArg());var names=new java.util.ArrayList<String>();
                for(var element:projection.getProjectionElemList().getElements()){
                    String name=element.getProjectionAlias().orElse(element.getName());
                    if(!name.equals(element.getName()))input=new LogicalPlan.Extend(input,name,new io.euphorya.algebra.RdfExpression.Variable(element.getName()));
                    names.add(name);
                }
                yield new LogicalPlan.Project(input,names);
            }
            case Order order -> new LogicalPlan.Order(lower(order.getArg()),order.getElements().stream()
                    .map(e->new io.euphorya.algebra.SolutionModifier.Key(new ExpressionLowering().lower(e.getExpr()),e.isAscending())).toList());
            case Reduced reduced -> lower(reduced.getArg());
            case Distinct distinct -> new LogicalPlan.Distinct(lower(distinct.getArg()));
            case Slice slice -> new LogicalPlan.Slice(lower(slice.getArg()), Math.max(0, slice.getOffset()), slice.getLimit() < 0 ? Long.MAX_VALUE : slice.getLimit());
            case SingletonSet ignored -> new LogicalPlan.Unit();
            default -> throw unsupported(expression.getClass().getSimpleName());
        };
    }
    /** RDF4J expands a repeated endpoint into a generated variable plus sameTerm.
     * Fold only that exact, fully bound single-pattern form; this is not general FILTER lowering.
     */
    private LogicalPlan repeatedVariable(Filter filter,LogicalPlan input) {
        if(!(filter.getCondition() instanceof SameTerm same)||!(same.getLeftArg() instanceof Var left)
                ||!(same.getRightArg() instanceof Var right)||left.hasValue()||right.hasValue()
                ||left.isAnonymous()==right.isAnonymous())return null;
        Var generated=left.isAnonymous()?left:right,visible=left.isAnonymous()?right:left;
        if(!(input instanceof LogicalPlan.Match match))return null;
        var variables=new java.util.HashSet<String>();
        for(var slot:java.util.List.of(match.subject(),match.predicate(),match.object()))
            if(slot instanceof Slot.Variable v)variables.add(v.name());
        if(match.graph() instanceof GraphScope.Named n&&n.name() instanceof Slot.Variable v)variables.add(v.name());
        if(!variables.contains(generated.getName())||!variables.contains(visible.getName()))return null;
        java.util.function.UnaryOperator<Slot> rename=slot->slot instanceof Slot.Variable v&&v.name().equals(generated.getName())
                ?new Slot.Variable(visible.getName()):slot;
        GraphScope graph=match.graph() instanceof GraphScope.Named n?new GraphScope.Named(rename.apply(n.name())):match.graph();
        return new LogicalPlan.Match(graph,rename.apply(match.subject()),rename.apply(match.predicate()),rename.apply(match.object()));
    }
    private Slot slot(Var variable) {
        if (variable == null) throw unsupported("Missing graph variable");
        return variable.hasValue() ? new Slot.Constant(term(variable.getValue())) : new Slot.Variable(variable.getName());
    }
    private Term term(Value value) {
        return switch (value) {
            case IRI iri -> new Term.Iri(iri.stringValue());
            case Literal literal -> new Term.Literal(literal.getLabel(), new Term.Iri(literal.getDatatype().stringValue()), literal.getLanguage());
            case BNode ignored -> throw unsupported("Constant blank node outside a scoped mapping");
            default -> throw unsupported("RDF term: " + value.getClass().getSimpleName());
        };
    }
    private UnsupportedOperationException unsupported(String feature) {
        return new UnsupportedOperationException("Not implemented: " + feature + "; see README.md#supported-scope");
    }
}
