package io.euphorya.storage.mvstore;

import io.euphorya.model.CloseableIterator;
import io.euphorya.storage.*;
import io.euphorya.storage.support.LockedKeyValueStore;
import org.h2.mvstore.MVMap;
import org.h2.mvstore.MVStore;
import java.nio.file.Path;
import java.util.*;

/** One map with hex keys preserving unsigned ordering. Shared lifecycle/isolation lives in storage-api. */
public final class MvStoreKeyValueStore extends LockedKeyValueStore {
    private static final HexFormat HEX = HexFormat.of();
    private final MVStore store;
    private final MVMap<String, byte[]> data;
    public MvStoreKeyValueStore(Path file) { this(StorageConfig.local(file)); }
    public MvStoreKeyValueStore(StorageConfig config) {
        MVStore opened = null;
        try {
            opened = new MVStore.Builder().fileName(config.location().toString()).cacheSize(config.cacheMiB()).autoCommitDisabled().open();
            data = opened.openMap("bytes-v0"); opened.commit(); store = opened;
        } catch (RuntimeException e) {
            if (opened != null) try { opened.closeImmediately(); } catch (RuntimeException cleanup) { e.addSuppressed(cleanup); }
            throw new StorageException("Cannot open MVStore", e);
        }
    }
    protected BackendTransaction openTransaction(Mode mode) {
        return new BackendTransaction() {
            public byte[] get(byte[] key) { try { return data.get(HEX.formatHex(key)); } catch (RuntimeException e) { throw failure(e); } }
            public void put(byte[] key, byte[] value) { try { data.put(HEX.formatHex(key), value); } catch (RuntimeException e) { throw failure(e); } }
            public void delete(byte[] key) { try { data.remove(HEX.formatHex(key)); } catch (RuntimeException e) { throw failure(e); } }
            public CloseableIterator<Entry> range(byte[] lower, byte[] upper) {
                String lo = HEX.formatHex(lower), hi = HEX.formatHex(upper);
                final org.h2.mvstore.Cursor<String, byte[]> cursor;
                try { cursor = data.cursor(lo); } catch (RuntimeException e) { throw failure(e); }
                return new CloseableIterator<>() {
                    String next;
                    public boolean hasNext() {
                        try {
                            if (next == null && cursor.hasNext()) { String candidate = cursor.next(); if (candidate.compareTo(hi) < 0) next = candidate; }
                            return next != null;
                        } catch (RuntimeException e) { throw failure(e); }
                    }
                    public Entry next() {
                        if (!hasNext()) throw new NoSuchElementException();
                        String key = next; next = null;
                        try { return new Entry(HEX.parseHex(key), data.get(key)); } catch (RuntimeException e) { throw failure(e); }
                    }
                    public void close() { next = null; }
                };
            }
            public void commit() { try { store.commit(); store.sync(); } catch (RuntimeException e) { throw failure(e); } }
            public void rollback() { try { store.rollback(); } catch (RuntimeException e) { throw failure(e); } }
            public void close() {}
        };
    }
    protected void closeBackend(boolean failed) {
        try { if (failed) store.closeImmediately(); else store.close(); } catch (RuntimeException e) { throw failure(e); }
    }
    private static StorageException failure(RuntimeException e) { return new StorageException("MVStore operation failed", e); }
}
