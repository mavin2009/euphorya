package io.euphorya.algebra;

import java.util.Objects;

/** Read-only graph projection of returned entities, with endpoint closure and identity set semantics. */
public record PropertyGraphConstruction(ParsedQuery input) {
    public PropertyGraphConstruction {
        Objects.requireNonNull(input);
        if (input.language() != QueryLanguage.OPENCYPHER_9) throw new IllegalArgumentException("Cypher input required");
        LogicalPlan plan = input.plan();
        while (true) {
            if (plan instanceof LogicalPlan.Slice s) plan = s.input();
            else if (plan instanceof LogicalPlan.Distinct d) plan = d.input();
            else break;
        }
        if (!(plan instanceof LogicalPlan.GraphProject project)
                || project.items().stream().anyMatch(p -> !(p.expression() instanceof GraphExpression.Variable)))
            throw new IllegalArgumentException("Graph results require RETURN node or relationship variables");
    }
}
