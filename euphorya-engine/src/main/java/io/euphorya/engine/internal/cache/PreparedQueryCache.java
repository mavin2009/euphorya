package io.euphorya.engine.internal.cache;

import io.euphorya.engine.PlanCachePolicy;
import io.euphorya.engine.internal.admission.CompilationAdmission;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.function.ToLongBiFunction;

/** Typed LRU bounded by entries and estimated metadata bytes; values own no execution resources. */
public final class PreparedQueryCache<K, P> {
    public record Stats(int size, long hits, long misses, long estimatedBytes, long peakEstimatedBytes,
                        long evictions, long bypasses) {}
    public record CompilationStats(long started, long reusedAfterAdmission) {}
    // Cache identity and generation keep languages/caches and clears independent.
    private record WorkKey(Object cache, Object key, long generation) {}
    private long compilations, reused;
    private record Entry<P>(P value, long bytes) {}
    private final CompilationAdmission admission;
    private final PlanCachePolicy.Limit limit;
    private final ToLongBiFunction<K, P> weigh;
    private final LinkedHashMap<K, Entry<P>> plans = new LinkedHashMap<>(16, 0.75f, true);
    private long hits, misses, bytes, peak, evictions, bypasses, generation;

    /** A weight of Long.MAX_VALUE denotes an unweighable or oversized entry and always bypasses retention. */
    public PreparedQueryCache(PlanCachePolicy.Limit limit, ToLongBiFunction<K, P> weigh) {
        this(limit, weigh, null);
    }

    public PreparedQueryCache(PlanCachePolicy.Limit limit, ToLongBiFunction<K, P> weigh, CompilationAdmission admission) {
        this.admission = admission;
        this.limit = Objects.requireNonNull(limit);
        this.weigh = Objects.requireNonNull(weigh);
    }

    public P get(K key, Supplier<P> compile) { return get(key, compile, () -> {}); }

    /** Validation runs while waiting, after admission, and before publication, outside coordination locks. */
    public P get(K key, Supplier<P> compile, Runnable beforeAdmission) {
        Objects.requireNonNull(key); Objects.requireNonNull(beforeAdmission);
        long startedGeneration;
        synchronized (this) {
            var entry = plans.get(key);
            if (entry != null) { hits++; return entry.value(); }
            misses++;
            startedGeneration = generation;
        }
        // Disabled retention cannot reuse a result; preserve independent compilation there.
        var workKey = limit.enabled() ? new WorkKey(this, key, startedGeneration) : new Object();
        try (var permit = admission == null ? null : admission.acquire(workKey, beforeAdmission)) {
            // A queued miss may now be a hit. A clear still fences this entire miss.
            if (admission != null) {
                beforeAdmission.run();
                synchronized (this) {
                    var existing = plans.get(key);
                    if (startedGeneration == generation && existing != null) { reused++; return existing.value(); }
                }
            }
            // Compilation and weighing never hold either coordination lock.
            synchronized (this) { compilations++; }
            var compiled = Objects.requireNonNull(compile.get());
            long charge = limit.enabled() ? weigh.applyAsLong(key, compiled) : Long.MAX_VALUE;
            if (charge < 1) throw new IllegalArgumentException("Cache weight must be positive");
            beforeAdmission.run();
            synchronized (this) {
                // A clear is an admission barrier for compilations that started before it.
                if (startedGeneration != generation) { bypasses++; return compiled; }
                var existing = plans.get(key);
                if (existing != null) return existing.value();
                if (!limit.enabled() || charge == Long.MAX_VALUE || charge > limit.maxEntryBytes()) {
                    bypasses++; return compiled;
                }
                // Subtraction keeps accounting safe even with very large caller-provided limits.
                while (plans.size() >= limit.maxEntries() || charge > limit.maxBytes() - bytes) {
                    bytes -= plans.pollFirstEntry().getValue().bytes();
                    evictions++;
                }
                plans.put(key, new Entry<>(compiled, charge)); bytes += charge; peak = Math.max(peak, bytes);
                return compiled;
            }
        }
    }

    public synchronized CompilationStats compilationStats() { return new CompilationStats(compilations, reused); }
    public synchronized void clear() { generation++; plans.clear(); bytes = 0; }
    public synchronized Stats stats() { return new Stats(plans.size(), hits, misses, bytes, peak, evictions, bypasses); }
}
