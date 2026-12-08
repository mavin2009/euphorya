package io.euphorya.storage.support;

import io.euphorya.model.CloseableIterator;
import io.euphorya.storage.KeyValueStore;
import java.util.*;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/** Shared conservative isolation: concurrent readers OR one writer, all resource ownership here.
 * Backend exceptions must be translated by the adapter. A failed commit/rollback poisons the handle.
 */
public abstract class LockedKeyValueStore implements KeyValueStore {
    private final ReentrantReadWriteLock gate = new ReentrantReadWriteLock(true);
    private volatile boolean failed;
    private boolean closed;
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
                            if (commit && failure == null) backend.commit(); else backend.rollback();
                        }
                    } catch (RuntimeException e) { failed = true; failure = collect(failure, e); }
                    finally {
                        try { backend.close(); } catch (RuntimeException e) { failed = true; failure = collect(failure, e); }
                        finally { done = true; held.unlock(); }
                    }
                    if (failure != null) throw failure;
                }
                public void commit() { finish(true); }
                public void close() { owner(); if (!done) finish(false); }
            };
        } catch (RuntimeException | Error e) { held.unlock(); throw e; }
    }
    private static RuntimeException collect(RuntimeException first, RuntimeException next) {
        if (first == null) return next;
        first.addSuppressed(next); return first;
    }
    @Override public final void close() {
        if (gate.getReadHoldCount() > 0 || gate.isWriteLockedByCurrentThread())
            throw new IllegalStateException("Close transactions before closing store");
        gate.writeLock().lock();
        try { if (!closed) { closed = true; closeBackend(failed); } }
        finally { gate.writeLock().unlock(); }
    }
}
