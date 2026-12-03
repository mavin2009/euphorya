package io.euphorya.engine;

import java.time.Duration;
import java.util.Objects;

/** Separate estimated memory budget for complete results, lazy indexes, active builds and leases. */
public record MaterializationPolicy(long maxBytes, long maxEntryBytes, int maxEntries, int maxRows,
        int maxIndexesPerEntry, long maxIndexBytes, int maxConcurrentBuilds, int maxWaiters, Duration retention) {
    public MaterializationPolicy {
        Objects.requireNonNull(retention);
        if (maxBytes < 1 || maxEntryBytes < 1 || maxEntryBytes > maxBytes || maxEntries < 1 || maxRows < 1
                || maxIndexesPerEntry < 0 || maxIndexBytes < 0 || maxIndexBytes > maxEntryBytes
                || maxConcurrentBuilds < 1 || maxWaiters < 0 || retention.isNegative() || retention.isZero()
                || retention.compareTo(Duration.ofDays(1)) > 0)
            throw new IllegalArgumentException("Invalid materialization limits");
    }
    public static MaterializationPolicy defaults() {
        return new MaterializationPolicy(16L<<20, 4L<<20, 32, 10_000, 2, 1L<<20, 2, 32, Duration.ofMinutes(5));
    }
}
