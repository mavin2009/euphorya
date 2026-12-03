package io.euphorya.engine.internal.admission;

import io.euphorya.engine.PreparationOverloadedException;
import io.euphorya.engine.PreparationPolicy;
import java.util.ArrayDeque;
import java.util.Objects;
import java.util.HashSet;
import java.util.Set;

/** Caller-thread admission, FIFO among runnable keys. Callbacks run outside this monitor. */
public final class CompilationAdmission {
    public record Stats(int active, int waiting, int peakActive, int peakWaiting,
                        long admitted, long rejected, long abandoned) {}
    private final PreparationPolicy policy;
    // Tickets deliberately use identity equality: several waiters may request the same key.
    private static final class Ticket {
        final Object key;
        Ticket(Object key) { this.key = key; }
    }
    private final ArrayDeque<Ticket> waiting = new ArrayDeque<>();
    private final Set<Object> activeKeys = new HashSet<>();
    private int active, peakActive, peakWaiting;
    private long admitted, rejected, abandoned;

    public CompilationAdmission(PreparationPolicy policy) { this.policy = Objects.requireNonNull(policy); }

    /** Budget checks occur at least every 25ms while waiting, subject to thread scheduling. */
    public Permit acquire(Runnable check) { return acquire(new Object(), check); }

    /** Equal keys serialize compilation without consuming an active slot while waiting. */
    public Permit acquire(Object key, Runnable check) {
        Objects.requireNonNull(key);
        Objects.requireNonNull(check).run();
        Ticket ticket;
        synchronized (this) {
            if (active < policy.maxActive() && !activeKeys.contains(key) && firstRunnable() == null) return admit(key);
            if (waiting.size() >= policy.maxWaiting()) {
                rejected++;
                throw new PreparationOverloadedException();
            }
            ticket = new Ticket(key);
            waiting.addLast(ticket);
            peakWaiting = Math.max(peakWaiting, waiting.size());
        }
        try {
            while (true) {
                check.run();
                synchronized (this) {
                    if (firstRunnable() == ticket && active < policy.maxActive()) {
                        waiting.remove(ticket);
                        notifyAll();
                        return admit(key);
                    }
                    try { wait(25); }
                    catch (InterruptedException failure) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("Query cancelled while waiting for preparation", failure);
                    }
                }
            }
        } finally {
            synchronized (this) {
                if (waiting.remove(ticket)) { abandoned++; notifyAll(); }
            }
        }
    }

    private Ticket firstRunnable() {
        for (var ticket : waiting) if (!activeKeys.contains(ticket.key)) return ticket;
        return null;
    }

    private Permit admit(Object key) {
        activeKeys.add(key);
        active++; admitted++; peakActive = Math.max(peakActive, active);
        return new Permit(key);
    }

    public final class Permit implements AutoCloseable {
        private boolean closed;
        private final Object key;
        private Permit(Object key) { this.key = key; }
        @Override public void close() {
            synchronized (CompilationAdmission.this) {
                if (!closed) { closed = true; activeKeys.remove(key); active--; CompilationAdmission.this.notifyAll(); }
            }
        }
    }

    public synchronized Stats stats() {
        return new Stats(active, waiting.size(), peakActive, peakWaiting, admitted, rejected, abandoned);
    }
}
