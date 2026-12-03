package io.euphorya.storage;

import io.euphorya.storage.support.LockedKeyValueStore;
import io.euphorya.model.CloseableIterator;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class LockedStoreFailureTest {
    private static final class FailingStore extends LockedKeyValueStore {
        boolean failCommit, failRollback, failCursor, backendClosed, cursorClosed, poisonedClose;
        int rollbacks;
        protected BackendTransaction openTransaction(Mode mode) {
            return new BackendTransaction() {
                public byte[] get(byte[] key) { return null; }
                public void put(byte[] key, byte[] value) {}
                public void delete(byte[] key) {}
                public CloseableIterator<Entry> range(byte[] lower, byte[] upper) {
                    return new CloseableIterator<>() {
                        public boolean hasNext() { return true; }
                        public Entry next() { return new Entry(new byte[]{1}, new byte[]{2}); }
                        public void close() { cursorClosed = true; if (failCursor) throw new StorageException("cursor", null); }
                    };
                }
                public void commit() { if (failCommit) throw new StorageException("unknown commit", null); }
                public void rollback() { rollbacks++; if (failRollback) throw new StorageException("rollback", null); }
                public void close() { backendClosed = true; }
            };
        }
        protected void closeBackend(boolean failed) { poisonedClose = failed; }
    }
    @Test void unknownCommitClosesResourcesReleasesGateAndPoisonsStoreWithoutReplay() {
        var store = new FailingStore(); store.failCommit = true;
        var tx = store.begin(KeyValueStore.Mode.WRITE); tx.range(new byte[0], new byte[]{2});
        assertThrows(StorageException.class, tx::commit);
        assertTrue(store.cursorClosed); assertTrue(store.backendClosed); assertEquals(0, store.rollbacks);
        tx.close(); assertThrows(IllegalStateException.class, () -> store.begin(KeyValueStore.Mode.READ));
        store.close(); assertTrue(store.poisonedClose);
    }
    @Test void failedRollbackAlsoPoisonsStoreAndReleasesGate() {
        var store = new FailingStore(); store.failRollback = true;
        var tx = store.begin(KeyValueStore.Mode.WRITE);
        assertThrows(StorageException.class, tx::close); assertTrue(store.backendClosed);
        assertThrows(IllegalStateException.class, () -> store.begin(KeyValueStore.Mode.READ));
        store.close(); assertTrue(store.poisonedClose);
    }
    @Test void cursorCloseFailurePreventsCommitAndRollsBack() {
        var store = new FailingStore(); store.failCursor = true;
        var tx = store.begin(KeyValueStore.Mode.WRITE); tx.range(new byte[0], new byte[]{2});
        assertThrows(StorageException.class, tx::commit); assertEquals(1, store.rollbacks); assertTrue(store.backendClosed);
        store.failCursor = false;
        try (var read = store.begin(KeyValueStore.Mode.READ)) { assertTrue(read.get(new byte[0]).isEmpty()); }
        store.close();
    }
}
