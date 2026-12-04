package io.euphorya.engine;

import io.euphorya.source.QueryBudget;
import java.util.Objects;

/** Boolean result over a pinned source snapshot; closes immediately after the first solution. */
public record PreparedAsk(PreparedSelect solutions) {
    public PreparedAsk {Objects.requireNonNull(solutions);}
    public boolean execute(QueryBudget budget) {
        try(var result=solutions.execute(budget)){return result.hasNext();}
    }
}
