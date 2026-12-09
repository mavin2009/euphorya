package io.euphorya.engine;

import io.euphorya.algebra.RdfConstruction;
import io.euphorya.runtime.ConstructExecution;
import io.euphorya.source.QueryBudget;
import java.util.List;

/** Reusable optimized solution plan and immutable RDF template; execution state is never shared. */
public record PreparedConstruct(PreparedSelect solutions, List<RdfConstruction.Triple> template) {
    public PreparedConstruct { java.util.Objects.requireNonNull(solutions); template = List.copyOf(template); }
    public ConstructExecution execute(QueryBudget budget) {
        return new ConstructExecution(solutions.execute(budget), template, budget);
    }
}
