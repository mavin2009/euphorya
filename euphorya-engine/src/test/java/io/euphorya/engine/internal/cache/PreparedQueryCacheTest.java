package io.euphorya.engine.internal.cache;

import io.euphorya.engine.PlanCachePolicy;
import org.junit.jupiter.api.Test;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class PreparedQueryCacheTest {
    @Test void bytePressureEvictsLeastRecentlyUsedBeforeEntryCapacity() {
        var cache = new PreparedQueryCache<String, String>(new PlanCachePolicy.Limit(10, 10, 10), (key, value) -> value.length());
        cache.get("a", () -> "aaaa"); cache.get("b", () -> "bbbb");
        cache.get("a", () -> { throw new AssertionError("Expected hit"); });
        cache.get("c", () -> "cccc");
        assertEquals(2, cache.stats().size()); assertEquals(8, cache.stats().estimatedBytes()); assertEquals(1, cache.stats().evictions());
        cache.get("a", () -> { throw new AssertionError("Recently used entry was evicted"); });
        assertEquals("new", cache.get("b", () -> "new"));
        assertTrue(cache.stats().peakEstimatedBytes() <= 10);
    }

    @Test void oversizedEntriesBypassWithoutEvictingHotPlans() {
        var cache = new PreparedQueryCache<String, String>(new PlanCachePolicy.Limit(1, 10, 6), (key, value) -> value.length());
        cache.get("hot", () -> "small");
        assertEquals("oversized", cache.get("big", () -> "oversized"));
        assertEquals("small", cache.get("hot", () -> { throw new AssertionError("Hot entry evicted"); }));
        assertEquals(1, cache.stats().bypasses()); assertEquals(0, cache.stats().evictions());
        assertEquals(5, cache.stats().estimatedBytes());
    }

    @Test void disabledAndFailedAdmissionsLeaveNoRetainedState() {
        var disabled = new PreparedQueryCache<String, String>(PlanCachePolicy.Limit.disabled(), (key, value) -> { throw new AssertionError("Disabled cache weighed value"); });
        assertEquals("result", disabled.get("q", () -> "result")); assertEquals(1, disabled.stats().bypasses()); assertEquals(0, disabled.stats().estimatedBytes());
        var cache = new PreparedQueryCache<String, String>(new PlanCachePolicy.Limit(2, 10, 10), (key, value) -> 5);
        cache.get("hot", () -> "hot");
        assertThrows(IllegalStateException.class, () -> cache.get("failed", () -> { throw new IllegalStateException("compile"); }));
        assertThrows(IllegalStateException.class, () -> cache.get("cancelled", () -> "valid", () -> { throw new IllegalStateException("cancelled after weighing"); }));
        assertEquals(1, cache.stats().size()); assertEquals(5, cache.stats().estimatedBytes()); assertEquals(0, cache.stats().evictions());
    }

    @Test void accountingCannotOverflowAndUnknownWeightsAreNeverAdmitted() {
        var cache = new PreparedQueryCache<String, Long>(new PlanCachePolicy.Limit(2, Long.MAX_VALUE, Long.MAX_VALUE), (key, value) -> value);
        cache.get("a", () -> Long.MAX_VALUE - 1); cache.get("b", () -> 2L);
        assertEquals(2, cache.stats().estimatedBytes()); assertEquals(1, cache.stats().evictions());
        cache.get("unknown", () -> Long.MAX_VALUE); assertEquals(1, cache.stats().bypasses());
        assertEquals(2, cache.stats().estimatedBytes());
    }

    @Test void concurrentSameKeyMissesChargeOnlyOnePublishedEntry() throws Exception {
        var cache = new PreparedQueryCache<String, Object>(new PlanCachePolicy.Limit(5, 100, 100), (key, value) -> 10);
        var started = new CountDownLatch(2); var release = new CountDownLatch(1);
        try (var threads = Executors.newFixedThreadPool(2)) {
            Callable<Object> work = () -> cache.get("key", () -> { started.countDown(); await(release); return new Object(); });
            var a = threads.submit(work); var b = threads.submit(work);
            try { assertTrue(started.await(5, TimeUnit.SECONDS)); } finally { release.countDown(); }
            assertSame(a.get(5, TimeUnit.SECONDS), b.get(5, TimeUnit.SECONDS));
            assertEquals(1, cache.stats().size()); assertEquals(10, cache.stats().estimatedBytes()); assertEquals(2, cache.stats().misses());
        }
    }

    @Test void blockedMissDoesNotBlockHitsAndClearPreventsLateRepopulation() throws Exception {
        var cache = new PreparedQueryCache<String, String>(new PlanCachePolicy.Limit(5, 100, 100), (key, value) -> 10);
        cache.get("hot", () -> "hot");
        var started = new CountDownLatch(1); var release = new CountDownLatch(1);
        try (var threads = Executors.newFixedThreadPool(2)) {
            var miss = threads.submit(() -> cache.get("cold", () -> { started.countDown(); await(release); return "cold"; }));
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS));
                assertEquals("hot", threads.submit(() -> cache.get("hot", () -> "wrong")).get(5, TimeUnit.SECONDS));
                cache.clear(); assertEquals(0, cache.stats().estimatedBytes());
            } finally { release.countDown(); }
            assertEquals("cold", miss.get(5, TimeUnit.SECONDS));
            assertEquals(0, cache.stats().size()); assertEquals(1, cache.stats().bypasses());
            assertEquals("fresh", cache.get("cold", () -> "fresh")); assertEquals(10, cache.stats().estimatedBytes());
        }
    }
    @Test void queuedDuplicatesReusePublishedPlansAndHotHitsBypassSaturation() throws Exception {
        var gate = new io.euphorya.engine.internal.admission.CompilationAdmission(new io.euphorya.engine.PreparationPolicy(1, 1));
        var cache = new PreparedQueryCache<String, Object>(new PlanCachePolicy.Limit(5, 100, 100), (key, value) -> 10, gate);
        var hot = cache.get("hot", Object::new);
        var started = new CountDownLatch(1); var release = new CountDownLatch(1);
        var waiting = new CountDownLatch(1); var calls = new AtomicInteger();
        try (var threads = Executors.newFixedThreadPool(2)) {
            var owner = threads.submit(() -> cache.get("cold", () -> {
                calls.incrementAndGet(); started.countDown(); await(release); return new Object();
            }));
            Future<Object> duplicate;
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS));
                duplicate = threads.submit(() -> cache.get("cold", () -> { calls.incrementAndGet(); return new Object(); },
                        () -> { if (gate.stats().waiting() == 1) waiting.countDown(); }));
                assertTrue(waiting.await(5, TimeUnit.SECONDS));
                assertSame(hot, cache.get("hot", Object::new));
                assertThrows(io.euphorya.engine.PreparationOverloadedException.class, () -> cache.get("overflow", Object::new));
            } finally { release.countDown(); }
            assertSame(owner.get(5, TimeUnit.SECONDS), duplicate.get(5, TimeUnit.SECONDS));
            assertEquals(1, calls.get()); assertEquals(0, gate.stats().active());
        }
    }

    @Test void failuresAtCompilationWeighingAndValidationReturnPermits() {
        var gate = new io.euphorya.engine.internal.admission.CompilationAdmission(new io.euphorya.engine.PreparationPolicy(1, 0));
        var cache = new PreparedQueryCache<String, Object>(new PlanCachePolicy.Limit(5, 100, 100),
                (key, value) -> { if (key.equals("weigh")) throw new IllegalStateException("weigh"); return 10; }, gate);
        assertThrows(IllegalStateException.class, () -> cache.get("compile", () -> { throw new IllegalStateException("compile"); }));
        assertThrows(IllegalStateException.class, () -> cache.get("weigh", Object::new));
        var compiled = new java.util.concurrent.atomic.AtomicBoolean();
        assertThrows(IllegalStateException.class, () -> cache.get("validate", () -> { compiled.set(true); return new Object(); },
                () -> { if (compiled.get()) throw new IllegalStateException("validate"); }));
        assertEquals(0, gate.stats().active()); assertEquals(0, cache.stats().size());
        assertNotNull(cache.get("healthy", Object::new)); assertEquals(0, gate.stats().active());
    }

    @Test void clearFencesBothActiveAndQueuedMisses() throws Exception {
        var gate = new io.euphorya.engine.internal.admission.CompilationAdmission(new io.euphorya.engine.PreparationPolicy(1, 1));
        var cache = new PreparedQueryCache<String, String>(new PlanCachePolicy.Limit(5, 100, 100), (key, value) -> 10, gate);
        var started = new CountDownLatch(1); var release = new CountDownLatch(1); var waiting = new CountDownLatch(1);
        try (var threads = Executors.newFixedThreadPool(2)) {
            var owner = threads.submit(() -> cache.get("active", () -> { started.countDown(); await(release); return "active"; }));
            Future<String> queued;
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS));
                queued = threads.submit(() -> cache.get("queued", () -> "queued", () -> {
                    if (gate.stats().waiting() == 1) waiting.countDown();
                }));
                assertTrue(waiting.await(5, TimeUnit.SECONDS)); cache.clear();
            } finally { release.countDown(); }
            assertEquals("active", owner.get(5, TimeUnit.SECONDS)); assertEquals("queued", queued.get(5, TimeUnit.SECONDS));
            assertEquals(0, cache.stats().size()); assertEquals(2, cache.stats().bypasses());
            assertEquals(0, gate.stats().active()); assertEquals(0, gate.stats().waiting());
        }
    }

    @Test void failedOwnerDoesNotFailTheNextCaller() throws Exception {
        var gate = new io.euphorya.engine.internal.admission.CompilationAdmission(new io.euphorya.engine.PreparationPolicy(2, 1));
        var cache = new PreparedQueryCache<String, String>(new PlanCachePolicy.Limit(5, 100, 100), (key, value) -> 10, gate);
        var started = new CountDownLatch(1); var release = new CountDownLatch(1); var waiting = new CountDownLatch(1);
        try (var threads = Executors.newFixedThreadPool(2)) {
            var owner = threads.submit(() -> cache.get("same", () -> {
                started.countDown(); await(release); throw new IllegalStateException("Owner cancelled");
            }));
            Future<String> queued;
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS));
                queued = threads.submit(() -> cache.get("same", () -> "healthy", () -> {
                    if (gate.stats().waiting() == 1) waiting.countDown();
                }));
                assertTrue(waiting.await(5, TimeUnit.SECONDS));
            } finally { release.countDown(); }
            assertThrows(ExecutionException.class, () -> owner.get(5, TimeUnit.SECONDS));
            assertEquals("healthy", queued.get(5, TimeUnit.SECONDS));
            assertEquals(1, cache.stats().size()); assertEquals(0, gate.stats().active());
        }
    }

    private static void await(CountDownLatch latch) {
        try { if (!latch.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Timed out"); }
        catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new IllegalStateException(failure); }
    }
}
