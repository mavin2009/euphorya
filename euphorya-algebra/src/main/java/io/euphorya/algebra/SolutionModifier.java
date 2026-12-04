package io.euphorya.algebra;

import java.util.*;

/** Solution-sequence operators retained at subquery boundaries. */
public sealed interface SolutionModifier {
    record Project(List<String> variables) implements SolutionModifier {public Project {variables=List.copyOf(variables);}}
    record Distinct() implements SolutionModifier {}
    record Slice(long offset,long limit) implements SolutionModifier {
        public Slice {if(offset<0||limit<0)throw new IllegalArgumentException("Negative slice");}
    }
    record Key(RdfExpression expression,boolean ascending){public Key {Objects.requireNonNull(expression);}}
    /** maxRows bounds retained candidates only; OFFSET/LIMIT remains a separate semantic operator. */
    record Order(List<Key> keys,long maxRows) implements SolutionModifier {
        public Order {keys=List.copyOf(keys);if(maxRows<0)throw new IllegalArgumentException("Negative order bound");}
    }
}
