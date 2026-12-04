package io.euphorya.engine.internal.compile;

import io.euphorya.algebra.LogicalPlan;
import io.euphorya.algebra.ParsedQuery;
import io.euphorya.algebra.PropertyPattern;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/** Source-independent syntax and conservative leaf dependencies, including both sides of OPTIONAL. */
public record QueryTemplate(ParsedQuery parsed, List<LogicalPlan.Match> rdfPatterns,
                            List<PropertyPattern> graphPatterns) {
    public QueryTemplate {
        rdfPatterns = List.copyOf(rdfPatterns);
        graphPatterns = List.copyOf(graphPatterns);
    }

    public java.util.Set<String> outputVariables() { return variables(parsed.plan()); }
    private static java.util.Set<String> variables(LogicalPlan plan) {
        return switch (plan) {
            case LogicalPlan.Order o -> variables(o.input());
            case LogicalPlan.Filter f -> variables(f.input());
            case LogicalPlan.Extend e -> union(variables(e.input()),java.util.Set.of(e.variable()));
            case LogicalPlan.Project p -> java.util.Set.copyOf(p.variables());
            case LogicalPlan.GraphProject p -> p.items().stream().map(LogicalPlan.GraphProjection::name).collect(java.util.stream.Collectors.toUnmodifiableSet());
            case LogicalPlan.Distinct d -> variables(d.input());
            case LogicalPlan.Slice s -> variables(s.input());
            case LogicalPlan.Join j -> union(variables(j.left()), variables(j.right()));
            case LogicalPlan.LeftJoin j -> union(variables(j.left()), variables(j.right()));
            case LogicalPlan.Match m -> {
                var names = new java.util.HashSet<String>();
                for (var slot : List.of(m.subject(),m.predicate(),m.object())) if (slot instanceof io.euphorya.algebra.Slot.Variable v) names.add(v.name());
                if (m.graph() instanceof io.euphorya.algebra.GraphScope.Named n && n.name() instanceof io.euphorya.algebra.Slot.Variable v) names.add(v.name());
                yield java.util.Set.copyOf(names);
            }
            case LogicalPlan.PropertyMatch p -> {
                var names = new java.util.HashSet<String>();p.pattern().nodes().forEach(n -> names.add(n.variable()));
                p.pattern().relationships().forEach(r -> r.variable().ifPresent(names::add));yield java.util.Set.copyOf(names);
            }
            case LogicalPlan.Minus m -> variables(m.left());
            case LogicalPlan.Union u -> union(variables(u.left()),variables(u.right()));
            case LogicalPlan.Values v -> v.variables();
            case LogicalPlan.Unit ignored -> java.util.Set.of();
        };
    }
    private static java.util.Set<String> union(java.util.Set<String> left, java.util.Set<String> right) {
        var result = new java.util.HashSet<>(left);result.addAll(right);return java.util.Set.copyOf(result);
    }

    public static QueryTemplate of(ParsedQuery parsed) {
        var rdf = new ArrayList<LogicalPlan.Match>();
        var graph = new ArrayList<PropertyPattern>();
        var pending = new ArrayDeque<LogicalPlan>();
        pending.push(parsed.plan());
        while (!pending.isEmpty()) {
            switch (pending.pop()) {
                case LogicalPlan.Match match -> {
                    if (rdf.size() >= 256) throw new IllegalArgumentException("RDF query exceeds 256 patterns");
                    rdf.add(match);
                }
                case LogicalPlan.PropertyMatch match -> graph.add(match.pattern());
                case LogicalPlan.Join join -> { pending.push(join.right()); pending.push(join.left()); }
                case LogicalPlan.LeftJoin join -> { pending.push(join.right()); pending.push(join.left()); }
                case LogicalPlan.Order o -> pending.push(o.input());
                case LogicalPlan.Filter f -> pending.push(f.input());
                case LogicalPlan.Extend e -> pending.push(e.input());
                case LogicalPlan.Project project -> pending.push(project.input());
                case LogicalPlan.GraphProject project -> pending.push(project.input());
                case LogicalPlan.Distinct distinct -> pending.push(distinct.input());
                case LogicalPlan.Slice slice -> pending.push(slice.input());
                case LogicalPlan.Minus m -> {pending.push(m.right());pending.push(m.left());}
                case LogicalPlan.Union u -> {pending.push(u.right());pending.push(u.left());}
                case LogicalPlan.Values ignored -> { }
                case LogicalPlan.Unit ignored -> { }
            }
        }
        return new QueryTemplate(parsed, rdf, graph);
    }
}
