package io.euphorya.engine;

import java.util.Objects;

/** Per-engine metadata retention policy. Byte charges are estimates, not JVM heap/RSS limits. */
public record PlanCachePolicy(Limit templates, Limit sparql, Limit cypher) {
    public PlanCachePolicy {
        Objects.requireNonNull(templates); Objects.requireNonNull(sparql); Objects.requireNonNull(cypher);
    }
    public record Limit(int maxEntries, long maxBytes, long maxEntryBytes) {
        public Limit {
            if (maxEntries < 0 || maxBytes < 0 || maxEntryBytes < 0 || maxEntryBytes > maxBytes)
                throw new IllegalArgumentException("Invalid cache retention limits");
        }
        public boolean enabled() { return maxEntries > 0 && maxBytes > 0 && maxEntryBytes > 0; }
        public static Limit disabled() { return new Limit(0, 0, 0); }
    }
    public static PlanCachePolicy defaults() {
        return new PlanCachePolicy(new Limit(128, 4L << 20, 256L << 10),
                new Limit(128, 8L << 20, 1L << 20), new Limit(128, 4L << 20, 512L << 10));
    }
    public static PlanCachePolicy disabled() {
        return new PlanCachePolicy(Limit.disabled(), Limit.disabled(), Limit.disabled());
    }
}
