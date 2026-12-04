package io.euphorya.runtime;

import io.euphorya.algebra.RdfExpression;
import io.euphorya.model.*;
import io.euphorya.runtime.internal.expression.ScalarExpressions;
import java.util.Optional;

/** Shared scalar semantics for runtime operators and planner-installed scan predicates. */
public final class RdfExpressions {
    private RdfExpressions(){}
    public static boolean test(RdfExpression expression,QueryRow row){return ScalarExpressions.test(expression,row);}
    public static Optional<Term> evaluate(RdfExpression expression,QueryRow row){return ScalarExpressions.optional(expression,row);}
}
