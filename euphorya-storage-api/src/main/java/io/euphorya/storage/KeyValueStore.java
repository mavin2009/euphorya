package io.euphorya.storage;

import io.euphorya.model.CloseableIterator;
import java.util.Optional;

/** Ordered opaque bytes. Adapters provide concurrent readers OR one writer; readers block writers.
 * Transactions are thread confined, read their own writes, and own their cursors. No nesting.
 * Successful write commits include durable sync. Commit failures may have an unknown outcome.
 */
public interface KeyValueStore extends AutoCloseable {
    enum Mode { READ, WRITE }
    Transaction begin(Mode mode);
    default java.util.Map<String,Long> diagnostics(){return java.util.Map.of();}
    record MaintenanceStats(long steps,long deferred,long failures,boolean pending) {}
    default MaintenanceStats maintenanceStats(){return new MaintenanceStats(0,0,0,false);}
    @Override void close();

    interface Transaction extends AutoCloseable {
        Optional<byte[]> get(byte[] key);
        /** Unsigned lexicographic order, finite lower inclusive and upper exclusive bounds.
         * Close active ranges before writes; commit/close automatically releases remaining cursors.
         */
        CloseableIterator<Entry> range(byte[] lower, byte[] upper);
        /** Exact range count from ordered-tree metadata when available; must not scan entries.
         * Providers without subtree counts return empty so callers use conservative estimates.
         */
        default java.util.OptionalLong rangeCardinality(byte[] lower, byte[] upper) { return java.util.OptionalLong.empty(); }
        void put(byte[] key, byte[] value);
        void delete(byte[] key);
        /** Atomically publish all writes; a successful return includes durable sync. */
        void commit();
        /** Closing an uncommitted write transaction rolls it back. */
        @Override void close();
    }
    record Entry(byte[] key, byte[] value) {
        public Entry { key = key.clone(); value = value.clone(); }
        @Override public byte[] key() { return key.clone(); }
        @Override public byte[] value() { return value.clone(); }
    }
}
