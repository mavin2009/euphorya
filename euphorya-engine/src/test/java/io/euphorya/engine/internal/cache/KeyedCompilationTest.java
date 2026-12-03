package io.euphorya.engine.internal.cache;

import io.euphorya.engine.*;
import io.euphorya.engine.internal.admission.CompilationAdmission;
import io.euphorya.source.QueryBudget;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import static org.junit.jupiter.api.Assertions.*;

class KeyedCompilationTest {
    private static PreparedQueryCache<String, Object> cache(CompilationAdmission gate) {
        return new PreparedQueryCache<>(new PlanCachePolicy.Limit(16, 1000, 1000), (k, v) -> 10, gate);
    }

    @Test void eightIdenticalMissesCompileOnceWithoutBlockingUnrelatedWork() throws Exception {
        var gate = new CompilationAdmission(new PreparationPolicy(8, 7));
        var cache = cache(gate); var started = new CountDownLatch(1); var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        try (var threads = Executors.newFixedThreadPool(8)) {
            var owner = threads.submit(() -> cache.get("same", () -> {
                calls.incrementAndGet(); started.countDown(); await(release); return new Object();
            }));
            var followers = new ArrayList<Future<Object>>();
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS));
                for (int i = 0; i < 7; i++) followers.add(threads.submit(() -> cache.get("same", () -> {
                    calls.incrementAndGet(); return new Object();
                })));
                until(() -> gate.stats().waiting() == 7);
                assertEquals(1, gate.stats().active(), "Duplicates must not reserve compiler slots");
                assertThrows(PreparationOverloadedException.class, () -> cache.get("same", Object::new));
                assertNotNull(cache.get("other", Object::new), "Runnable work may use spare capacity despite blocked duplicates");
            } finally { release.countDown(); }
            var result = owner.get(5, TimeUnit.SECONDS);
            for (var follower : followers) assertSame(result, follower.get(5, TimeUnit.SECONDS));
            assertEquals(1, calls.get());
            assertEquals(new PreparedQueryCache.CompilationStats(2, 7), cache.compilationStats());
            assertEquals(0, gate.stats().active()); assertEquals(0, gate.stats().waiting());
        }
    }

    @Test void cancelledFollowerDoesNotCancelOwnerOrHealthyFollower() throws Exception {
        var gate = new CompilationAdmission(new PreparationPolicy(4, 2));
        var cache = cache(gate); var started = new CountDownLatch(1); var release = new CountDownLatch(1);
        var cancelled = new AtomicBoolean();
        var budget = new QueryBudget(1024, 0, Instant.MAX, cancelled::get);
        try (var threads = Executors.newFixedThreadPool(3)) {
            var owner = threads.submit(() -> cache.get("same", () -> { started.countDown(); await(release); return new Object(); }));
            Future<Object> healthy;
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS));
                var follower = threads.submit(() -> cache.get("same", () -> { throw new AssertionError("Cancelled follower compiled"); }, budget::check));
                until(() -> gate.stats().waiting() == 1);
                healthy = threads.submit(() -> cache.get("same", () -> { throw new AssertionError("Duplicate compilation"); }));
                until(() -> gate.stats().waiting() == 2);
                cancelled.set(true);
                var failure = assertThrows(ExecutionException.class, () -> follower.get(5, TimeUnit.SECONDS));
                assertInstanceOf(IllegalStateException.class, failure.getCause());
                assertFalse(owner.isDone()); assertFalse(healthy.isDone());
                assertEquals(1, gate.stats().active()); assertEquals(1, gate.stats().waiting());
            } finally { cancelled.set(true); release.countDown(); }
            assertSame(owner.get(5, TimeUnit.SECONDS), healthy.get(5, TimeUnit.SECONDS));
            assertEquals(1, cache.compilationStats().started()); assertEquals(1, gate.stats().abandoned());
        }
    }

    @Test void clearStartsAnIndependentGenerationAndOldWaitersCannotReplaceIt() throws Exception {
        var gate = new CompilationAdmission(new PreparationPolicy(4, 2));
        var cache = cache(gate); var started = new CountDownLatch(1); var release = new CountDownLatch(1);
        var oldValue = new Object(); var queuedValue = new Object(); var newValue = new Object();
        try (var threads = Executors.newFixedThreadPool(2)) {
            var owner = threads.submit(() -> cache.get("same", () -> { started.countDown(); await(release); return oldValue; }));
            Future<Object> follower;
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS));
                follower = threads.submit(() -> cache.get("same", () -> queuedValue));
                until(() -> gate.stats().waiting() == 1);
                cache.clear();
                assertSame(newValue, cache.get("same", () -> newValue));
            } finally { release.countDown(); }
            assertSame(oldValue, owner.get(5, TimeUnit.SECONDS));
            assertSame(queuedValue, follower.get(5, TimeUnit.SECONDS));
            assertSame(newValue, cache.get("same", () -> { throw new AssertionError("Current plan lost"); }));
            assertEquals(2, cache.stats().bypasses()); assertEquals(1, cache.stats().size());
            assertEquals(0, gate.stats().active()); assertEquals(0, gate.stats().waiting());
        }
    }

    @Test void cacheIdentitySeparatesEqualKeys() throws Exception {
        var gate = new CompilationAdmission(new PreparationPolicy(2, 1));
        var first = cache(gate); var second = cache(gate);
        var started = new CountDownLatch(1); var release = new CountDownLatch(1);
        try (var threads = Executors.newSingleThreadExecutor()) {
            var owner = threads.submit(() -> first.get("same", () -> { started.countDown(); await(release); return new Object(); }));
            Object other;
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS));
                other = second.get("same", Object::new);
            } finally { release.countDown(); }
            assertNotSame(other, owner.get(5, TimeUnit.SECONDS));
            assertEquals(2, gate.stats().peakActive()); assertEquals(0, gate.stats().peakWaiting());
        }
    }

    @Test void oversizedResultsAreNotRetainedAsCoordinationState() throws Exception {
        var gate = new CompilationAdmission(new PreparationPolicy(2, 1));
        var cache = new PreparedQueryCache<String, Object>(new PlanCachePolicy.Limit(1, 10, 10), (k, v) -> 11, gate);
        var started = new CountDownLatch(1); var release = new CountDownLatch(1);
        try (var threads = Executors.newFixedThreadPool(2)) {
            var owner = threads.submit(() -> cache.get("same", () -> { started.countDown(); await(release); return new Object(); }));
            Future<Object> follower;
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS));
                follower = threads.submit(() -> cache.get("same", Object::new));
                until(() -> gate.stats().waiting() == 1);
            } finally { release.countDown(); }
            assertNotSame(owner.get(5, TimeUnit.SECONDS), follower.get(5, TimeUnit.SECONDS));
            assertEquals(2, cache.compilationStats().started()); assertEquals(0, cache.compilationStats().reusedAfterAdmission());
            assertEquals(0, cache.stats().size()); assertEquals(0, gate.stats().active()); assertEquals(0, gate.stats().waiting());
        }
    }

    @Test void disabledRetentionAllowsIndependentSameKeyCompilations() throws Exception {
        var gate = new CompilationAdmission(new PreparationPolicy(2, 0));
        var cache = new PreparedQueryCache<String, Object>(PlanCachePolicy.Limit.disabled(), (k, v) -> 10, gate);
        var started = new CountDownLatch(2); var release = new CountDownLatch(1);
        try (var threads = Executors.newFixedThreadPool(2)) {
            Callable<Object> work = () -> cache.get("same", () -> { started.countDown(); await(release); return new Object(); });
            var first = threads.submit(work); var second = threads.submit(work);
            try { assertTrue(started.await(5, TimeUnit.SECONDS)); } finally { release.countDown(); }
            assertNotSame(first.get(5, TimeUnit.SECONDS), second.get(5, TimeUnit.SECONDS));
            assertEquals(2, gate.stats().peakActive()); assertEquals(0, cache.stats().size());
            assertEquals(2, cache.compilationStats().started()); assertEquals(0, gate.stats().active());
        }
    }

    private static void until(BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() >= deadline) fail("Condition did not become true");
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
    }
    private static void await(CountDownLatch latch) {
        try { if (!latch.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Timed out"); }
        catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new IllegalStateException(failure); }
    }
}
