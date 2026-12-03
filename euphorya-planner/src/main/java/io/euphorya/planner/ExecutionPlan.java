package io.euphorya.planner;

import io.euphorya.algebra.QueryLanguage;
import java.util.Objects;

/** Required execution envelope: equality, null and expressions follow language semantics.
 * The native SELECT compiler produces this envelope; other language/source compilers remain pending.
 */
public record ExecutionPlan(QueryLanguage language, String graph, PhysicalPlan root) {
    public ExecutionPlan {
        Objects.requireNonNull(language); Objects.requireNonNull(root);
        if (graph == null || graph.isBlank()) throw new IllegalArgumentException("Graph scope required");
    }
}
