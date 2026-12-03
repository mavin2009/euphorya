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
                case LogicalPlan.Project project -> pending.push(project.input());
                case LogicalPlan.GraphProject project -> pending.push(project.input());
                case LogicalPlan.Distinct distinct -> pending.push(distinct.input());
                case LogicalPlan.Slice slice -> pending.push(slice.input());
                case LogicalPlan.Unit ignored -> { }
            }
        }
        return new QueryTemplate(parsed, rdf, graph);
    }
}
