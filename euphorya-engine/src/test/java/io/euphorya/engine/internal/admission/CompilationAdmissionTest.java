package io.euphorya.engine.internal.admission;

import io.euphorya.engine.*;
import io.euphorya.source.QueryBudget;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;
import java.util.concurrent.locks.LockSupport;
import static org.junit.jupiter.api.Assertions.*;

class CompilationAdmissionTest {
    @Test void boundedFifoQueueRejectsOverflowAndReleasesCapacity() throws Exception {
        var gate = new CompilationAdmission(new PreparationPolicy(1, 2));
        var order = new ConcurrentLinkedQueue<Integer>();
        var owner = gate.acquire(() -> {});
        try (var threads = Executors.newFixedThreadPool(2)) {
            try {
                var first = threads.submit(() -> { try (var permit = gate.acquire(() -> {})) { order.add(1); } });
                until(() -> gate.stats().waiting() == 1);
                var second = threads.submit(() -> { try (var permit = gate.acquire(() -> {})) { order.add(2); } });
                until(() -> gate.stats().waiting() == 2);
                assertThrows(PreparationOverloadedException.class, () -> gate.acquire(() -> {}));
                owner.close(); owner.close();
                first.get(5, TimeUnit.SECONDS); second.get(5, TimeUnit.SECONDS);
                assertEquals(java.util.List.of(1, 2), java.util.List.copyOf(order));
                assertEquals(new CompilationAdmission.Stats(0, 0, 1, 2, 3, 1, 0), gate.stats());
            } finally { owner.close(); }
        }
    }

    @Test void cancelledAndExpiredWaitersLeaveWithoutWaitingForTheOwner() throws Exception {
        for (boolean expire : new boolean[]{false, true}) {
            var gate = new CompilationAdmission(new PreparationPolicy(2, 1));
            var cancelled = new AtomicBoolean();
            var budget = new AtomicReference<>(new QueryBudget(1024, 0, Instant.MAX, cancelled::get));
            try (var owner = gate.acquire("same", () -> {}); var threads = Executors.newSingleThreadExecutor()) {
                try {
                    var waiter = threads.submit(() -> gate.acquire("same", () -> budget.get().check()));
                    until(() -> gate.stats().waiting() == 1);
                    if (expire) budget.set(new QueryBudget(1024, 0, Instant.EPOCH, () -> false));
                    else cancelled.set(true);
                    var error = assertThrows(ExecutionException.class, () -> waiter.get(5, TimeUnit.SECONDS));
                    assertTrue(error.getCause().getMessage().contains(expire ? "deadline" : "cancelled"));
                    assertEquals(0, gate.stats().waiting()); assertEquals(1, gate.stats().active());
                    assertEquals(1, gate.stats().abandoned());
                } finally { cancelled.set(true); }
            }
        }
    }

    @Test void interruptionPreservesFlagAndRemovesWaiter() throws Exception {
        var gate = new CompilationAdmission(new PreparationPolicy(2, 1));
        var interrupted = new AtomicBoolean(); var failed = new AtomicBoolean();
        var waiter = new Thread(() -> {
            try (var ignored = gate.acquire("same", () -> {})) { }
            catch (IllegalStateException expected) { failed.set(true); interrupted.set(Thread.currentThread().isInterrupted()); }
        });
        try (var owner = gate.acquire("same", () -> {})) {
            waiter.start();
            try { until(() -> gate.stats().waiting() == 1); }
            finally { waiter.interrupt(); waiter.join(5000); }
            assertFalse(waiter.isAlive()); assertTrue(failed.get()); assertTrue(interrupted.get());
            assertEquals(0, gate.stats().waiting()); assertEquals(1, gate.stats().abandoned());
        }
    }

    @Test void zeroQueueAndInvalidPoliciesFailExplicitly() {
        assertThrows(IllegalArgumentException.class, () -> new PreparationPolicy(0, 1));
        assertThrows(IllegalArgumentException.class, () -> new PreparationPolicy(1, -1));
        var gate = new CompilationAdmission(new PreparationPolicy(1, 0));
        try (var owner = gate.acquire(() -> {})) {
            assertThrows(PreparationOverloadedException.class, () -> gate.acquire(() -> {}));
        }
        assertThrows(IllegalStateException.class, () -> gate.acquire(() -> { throw new IllegalStateException("cancelled"); }));
        assertEquals(0, gate.stats().active()); assertEquals(0, gate.stats().waiting());
    }

    @Test void runnableKeysKeepFifoOrderWhileAnEarlierDuplicateIsBlocked() throws Exception {
        var gate = new CompilationAdmission(new PreparationPolicy(2, 3));
        var owner = gate.acquire("a", () -> {}); var occupied = gate.acquire("z", () -> {});
        var order = new ConcurrentLinkedQueue<String>();
        try (var threads = Executors.newFixedThreadPool(3)) {
            try {
                var duplicate = threads.submit(() -> { try (var permit = gate.acquire("a", () -> {})) { order.add("a"); } });
                until(() -> gate.stats().waiting() == 1);
                var first = threads.submit(() -> { try (var permit = gate.acquire("b", () -> {})) { order.add("b"); } });
                until(() -> gate.stats().waiting() == 2);
                var second = threads.submit(() -> { try (var permit = gate.acquire("c", () -> {})) { order.add("c"); } });
                until(() -> gate.stats().waiting() == 3);
                occupied.close();
                first.get(5, TimeUnit.SECONDS); second.get(5, TimeUnit.SECONDS);
                assertEquals(java.util.List.of("b", "c"), java.util.List.copyOf(order));
                assertFalse(duplicate.isDone());
                owner.close(); duplicate.get(5, TimeUnit.SECONDS);
                assertEquals(java.util.List.of("b", "c", "a"), java.util.List.copyOf(order));
                assertEquals(0, gate.stats().active()); assertEquals(0, gate.stats().waiting());
            } finally { occupied.close(); owner.close(); }
        }
    }

    private static void until(BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() >= deadline) fail("Condition did not become true");
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
    }
}
