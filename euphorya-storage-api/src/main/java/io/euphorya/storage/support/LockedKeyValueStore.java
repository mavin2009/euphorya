package io.euphorya.storage.support;

import io.euphorya.model.CloseableIterator;
import io.euphorya.storage.KeyValueStore;
import java.util.*;
import io.euphorya.storage.MaintenancePolicy;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/** Shared conservative isolation: concurrent readers OR one writer, all resource ownership here.
 * Backend exceptions must be translated by the adapter. A failed commit/rollback poisons the handle.
 */
public abstract class LockedKeyValueStore implements KeyValueStore {
    private final ReentrantReadWriteLock gate = new ReentrantReadWriteLock(true);
    private volatile boolean failed;
    private volatile boolean closed;
    private final AtomicInteger foreground=new AtomicInteger();
    private volatile long lastActivity=System.nanoTime();
    private volatile boolean maintenancePending;
    private final AtomicBoolean maintenanceCancelled=new AtomicBoolean();
    private final AtomicLong maintenanceSteps=new AtomicLong(),maintenanceDeferred=new AtomicLong(),maintenanceFailures=new AtomicLong();
    private ScheduledExecutorService maintenanceWorker;
    /** Called only after backend construction; a daemon never keeps a process alive. */
    protected final void startMaintenance(MaintenancePolicy policy){
        if(!policy.enabled())return;
        maintenanceWorker=Executors.newScheduledThreadPool(2,r->{var t=new Thread(r,"euphorya-storage-maintenance");t.setDaemon(true);return t;});
        maintenancePending=true; // Existing stores may already contain reclaimable pages.
        maintenanceWorker.scheduleWithFixedDelay(()->maintenanceTick(policy),100,Math.max(25,Math.min(1000,policy.idleMillis())),TimeUnit.MILLISECONDS);
    }
    protected boolean compactStep(int millis,java.util.function.BooleanSupplier cancelled){return false;}
    protected void cancelCompaction(){}
    /** Opt in only when physical maintenance is safe alongside independent read transactions.
     * The shared lifecycle lock still excludes writers and backend disposal. */
    protected boolean maintenanceAllowsConcurrentReads(){return false;}
    /** Native range jobs must be allowed to finish while idle; cancellation can discard their
     * entire output. Such backends opt out of timer cancellation but still yield to foreground. */
    protected boolean cancelAtSliceDeadline(){return true;}
    private void cancelMaintenance(){maintenanceCancelled.set(true);cancelCompaction();}
    private void maintenanceTick(MaintenancePolicy policy){
        if(closed||failed||!maintenancePending)return;
        java.util.concurrent.locks.Lock maintenanceLock=maintenanceAllowsConcurrentReads()?gate.readLock():gate.writeLock();
        if(foreground.get()!=0||System.nanoTime()-lastActivity<TimeUnit.MILLISECONDS.toNanos(policy.idleMillis())||gate.hasQueuedThreads()||!maintenanceLock.tryLock()){
            maintenanceDeferred.incrementAndGet();return;
        }
        ScheduledFuture<?> timer=null;
        try{
            maintenanceCancelled.set(false);
            if(closed||failed||foreground.get()!=0){maintenanceDeferred.incrementAndGet();return;}
            if(cancelAtSliceDeadline())timer=maintenanceWorker.schedule(this::cancelMaintenance,policy.sliceMillis(),TimeUnit.MILLISECONDS);
            boolean more=compactStep(policy.sliceMillis(),maintenanceCancelled::get);
            maintenanceSteps.incrementAndGet();maintenancePending=more||maintenanceCancelled.get();
        }catch(RuntimeException failure){maintenanceFailures.incrementAndGet();failed=true;}
        finally{if(timer!=null)timer.cancel(false);maintenanceLock.unlock();}
    }
    @Override public final MaintenanceStats maintenanceStats(){return new MaintenanceStats(maintenanceSteps.get(),maintenanceDeferred.get(),maintenanceFailures.get(),maintenancePending);}

    protected interface BackendTransaction extends AutoCloseable {
        byte[] get(byte[] key);
        CloseableIterator<Entry> range(byte[] lower, byte[] upper);
        default OptionalLong rangeCardinality(byte[] lower,byte[] upper){return OptionalLong.empty();}
        void put(byte[] key, byte[] value);
        void delete(byte[] key);
        void commit();
        void rollback();
        void close();
    }
    protected abstract BackendTransaction openTransaction(Mode mode);
    protected abstract void closeBackend(boolean failed);
    @Override public final Transaction begin(Mode mode) {
        Objects.requireNonNull(mode);
        if (gate.getReadHoldCount() > 0 || gate.isWriteLockedByCurrentThread())
            throw new IllegalStateException("Nested transactions are not supported");
        var held = mode == Mode.WRITE ? gate.writeLock() : gate.readLock();
        foreground.incrementAndGet();lastActivity=System.nanoTime();cancelMaintenance();
        held.lock();
        try {
            if (closed) throw new IllegalStateException("Store closed");
            if (failed) throw new IllegalStateException("Store unusable after storage failure; close and reopen before recovery");
            var backend = openTransaction(mode);
            return new Transaction() {
                private final Thread owner = Thread.currentThread();
                private final Set<CloseableIterator<Entry>> cursors = new HashSet<>();
                private boolean done;
                private void owner() { if (Thread.currentThread() != owner) throw new IllegalStateException("Thread confined transaction"); }
                private void check() { owner(); if (done) throw new IllegalStateException("Transaction closed"); }
                private void writable() {
                    check(); if (mode != Mode.WRITE) throw new IllegalStateException("Read only");
                    if (!cursors.isEmpty()) throw new IllegalStateException("Close range cursors before mutating a transaction");
                }
                public Optional<byte[]> get(byte[] key) { check(); return Optional.ofNullable(backend.get(Objects.requireNonNull(key))).map(byte[]::clone); }
                public OptionalLong rangeCardinality(byte[] lower,byte[] upper){
                    check();byte[] lo=lower.clone(),hi=upper.clone();
                    if(Arrays.compareUnsigned(lo,hi)>0)throw new IllegalArgumentException("Inverted range");
                    return backend.rangeCardinality(lo,hi);
                }
                public void put(byte[] key, byte[] value) { writable(); backend.put(Objects.requireNonNull(key).clone(), Objects.requireNonNull(value).clone()); }
                public void delete(byte[] key) { writable(); backend.delete(Objects.requireNonNull(key).clone()); }
                public CloseableIterator<Entry> range(byte[] lower, byte[] upper) {
                    check(); byte[] lo = lower.clone(), hi = upper.clone();
                    if (Arrays.compareUnsigned(lo, hi) > 0) throw new IllegalArgumentException("Inverted range");
                    var raw = backend.range(lo, hi);
                    var cursor = new CloseableIterator<Entry>() {
                        private boolean released;
                        public boolean hasNext() {
                            check(); if (released) return false;
                            try { if (raw.hasNext()) return true; close(); return false; }
                            catch (RuntimeException e) { try { close(); } catch (RuntimeException cleanup) { e.addSuppressed(cleanup); } throw e; }
                        }
                        public Entry next() {
                            if (!hasNext()) throw new NoSuchElementException();
                            try { return raw.next(); }
                            catch (RuntimeException e) { try { close(); } catch (RuntimeException cleanup) { e.addSuppressed(cleanup); } throw e; }
                        }
                        public void close() { owner(); if (!released) { released = true; cursors.remove(this); raw.close(); } }
                    };
                    cursors.add(cursor); return cursor;
                }
                private void finish(boolean commit) {
                    check(); RuntimeException failure = null;
                    for (var cursor : List.copyOf(cursors)) try { cursor.close(); }
                    catch (RuntimeException e) { failure = collect(failure, e); }
                    try {
                        if (mode == Mode.WRITE) {
                            if (commit && failure == null) {backend.commit();maintenancePending=true;} else backend.rollback();
                        }
                    } catch (RuntimeException e) { failed = true; failure = collect(failure, e); }
                    finally {
                        try { backend.close(); } catch (RuntimeException e) { failed = true; failure = collect(failure, e); }
                        finally { done = true; lastActivity=System.nanoTime();foreground.decrementAndGet();held.unlock(); }
                    }
                    if (failure != null) throw failure;
                }
                public void commit() { finish(true); }
                public void close() { owner(); if (!done) finish(false); }
            };
        } catch (RuntimeException | Error e) { foreground.decrementAndGet();held.unlock(); throw e; }
    }
    private static RuntimeException collect(RuntimeException first, RuntimeException next) {
        if (first == null) return next;
        first.addSuppressed(next); return first;
    }
    @Override public final void close() {
        if (gate.getReadHoldCount() > 0 || gate.isWriteLockedByCurrentThread())
            throw new IllegalStateException("Close transactions before closing store");
        cancelMaintenance();if(maintenanceWorker!=null)maintenanceWorker.shutdownNow();
        gate.writeLock().lock();
        try { if (!closed) { closed = true; closeBackend(failed); } }
        finally { gate.writeLock().unlock(); }
    }
}
