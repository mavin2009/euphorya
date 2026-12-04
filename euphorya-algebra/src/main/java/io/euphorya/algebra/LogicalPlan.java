package io.euphorya.algebra;

import java.util.List;
import java.util.Objects;

/** Shared structural nodes with distinct RDF and property-graph leaves.
 * Common node shapes do not authorize rewrites across language semantic profiles.
 */
public sealed interface LogicalPlan {
    record PropertyMatch(PropertyPattern pattern) implements LogicalPlan {
        public PropertyMatch { Objects.requireNonNull(pattern); }
    }
    record GraphProject(LogicalPlan input, List<GraphProjection> items) implements LogicalPlan {
        public GraphProject { Objects.requireNonNull(input); items = List.copyOf(items); }
    }
    record GraphProjection(String name, GraphExpression expression) {
        public GraphProjection { Objects.requireNonNull(name); Objects.requireNonNull(expression); }
    }
    record Match(GraphScope graph, Slot subject, Slot predicate, Slot object) implements LogicalPlan {
        public Match { Objects.requireNonNull(graph); Objects.requireNonNull(subject); Objects.requireNonNull(predicate); Objects.requireNonNull(object); }
    }
    /** SPARQL bag union; each branch may bind a different set of variables. */
    record Minus(LogicalPlan left,LogicalPlan right) implements LogicalPlan {
        public Minus {Objects.requireNonNull(left);Objects.requireNonNull(right);}
    }
    record Union(LogicalPlan left,LogicalPlan right) implements LogicalPlan {
        public Union {Objects.requireNonNull(left);Objects.requireNonNull(right);}
    }
    /** Inline solution mappings. Missing entries are UNDEF, not RDF null values. */
    record Values(java.util.Set<String> variables,List<io.euphorya.model.QueryRow> rows) implements LogicalPlan {
        public Values {
            variables=java.util.Set.copyOf(variables);rows=List.copyOf(rows);
            for(var row:rows)if(!variables.containsAll(row.values().keySet())
                    ||row.values().values().stream().anyMatch(v->!(v instanceof io.euphorya.model.Term)))
                throw new IllegalArgumentException("Invalid RDF VALUES row");
        }
    }
    record Join(LogicalPlan left, LogicalPlan right) implements LogicalPlan {
        public Join { Objects.requireNonNull(left); Objects.requireNonNull(right); }
    }
    /** SPARQL compatibility left join; an absent condition is true. */
    record LeftJoin(LogicalPlan left, LogicalPlan right, java.util.Optional<RdfExpression> condition) implements LogicalPlan {
        public LeftJoin(LogicalPlan left,LogicalPlan right){this(left,right,java.util.Optional.empty());}
        public LeftJoin { Objects.requireNonNull(condition); Objects.requireNonNull(left); Objects.requireNonNull(right); }
    }
    record Order(LogicalPlan input,List<SolutionModifier.Key> keys) implements LogicalPlan {
        public Order {Objects.requireNonNull(input);keys=List.copyOf(keys);}
    }
    record Filter(LogicalPlan input,RdfExpression condition) implements LogicalPlan {
        public Filter {Objects.requireNonNull(input);Objects.requireNonNull(condition);}
    }
    record Extend(LogicalPlan input,String variable,RdfExpression expression) implements LogicalPlan {
        public Extend {Objects.requireNonNull(input);Objects.requireNonNull(variable);Objects.requireNonNull(expression);}
    }
    record Project(LogicalPlan input, List<String> variables) implements LogicalPlan {
        public Project { Objects.requireNonNull(input); variables = List.copyOf(variables); }
    }
    record Distinct(LogicalPlan input) implements LogicalPlan {
        public Distinct { Objects.requireNonNull(input); }
    }
    record Slice(LogicalPlan input, long offset, long limit) implements LogicalPlan {
        public Slice { Objects.requireNonNull(input); if (offset < 0 || limit < 0) throw new IllegalArgumentException("Negative slice"); }
    }
    /** One empty binding, the join identity. */
    record Unit() implements LogicalPlan {}
}
