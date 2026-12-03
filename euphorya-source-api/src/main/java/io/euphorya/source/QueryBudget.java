package io.euphorya.source;

import java.time.Instant;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/** Shared query limits. The RDF executor accounts retained hash/distinct rows;
 * JVM RSS, source index memory, and disk spill accounting are not implemented.
 */
public record QueryBudget(long memoryBytes, long spillBytes, Instant deadline, BooleanSupplier cancelled) {
    public QueryBudget {
        if (memoryBytes <= 0 || spillBytes < 0) throw new IllegalArgumentException("Invalid budget");
        Objects.requireNonNull(deadline); Objects.requireNonNull(cancelled);
    }
    public void check() {
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted())
            throw new IllegalStateException("Query cancelled");
        if (!Instant.now().isBefore(deadline)) throw new IllegalStateException("Query deadline exceeded");
    }
}
