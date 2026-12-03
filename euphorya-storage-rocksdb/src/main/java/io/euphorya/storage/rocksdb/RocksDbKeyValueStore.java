package io.euphorya.storage.rocksdb;

import io.euphorya.model.CloseableIterator;
import io.euphorya.storage.*;
import io.euphorya.storage.support.LockedKeyValueStore;
import org.rocksdb.*;
import java.nio.file.Path;
import java.util.*;

/** Raw byte keys, atomic native transactions and synchronous WAL commits behind the shared contract. */
public final class RocksDbKeyValueStore extends LockedKeyValueStore {
    /** Per-store targets, not hard RSS limits. Transaction write sets consume additional native memory. */
    public record Tuning(int writeBufferMiB, int maxWriteBuffers, int backgroundJobs, int maxOpenFiles) {
        public Tuning {
            if (writeBufferMiB < 1 || writeBufferMiB > 4096 || maxWriteBuffers < 2 || maxWriteBuffers > 16
                    || backgroundJobs < 1 || backgroundJobs > 32 || maxOpenFiles < 32)
                throw new IllegalArgumentException("Invalid RocksDB resource targets");
        }
        public static Tuning smallMachine() { return new Tuning(16, 2, 2, 128); }
    }
    private final TransactionDB database;
    private final WriteOptions writes;
    private final List<RocksObject> resources;
    public RocksDbKeyValueStore(Path directory) { this(StorageConfig.local(directory)); }
    public RocksDbKeyValueStore(StorageConfig config) { this(config, Tuning.smallMachine()); }
    public RocksDbKeyValueStore(StorageConfig config, Tuning tuning) {
        Objects.requireNonNull(config); Objects.requireNonNull(tuning);
        var allocated = new ArrayList<RocksObject>();
        try {
            RocksDB.loadLibrary();
            var cache = new LRUCache((long)config.cacheMiB() << 20); allocated.addFirst(cache);
            var options = new Options(); allocated.addFirst(options);
            options.setCreateIfMissing(true).setWriteBufferSize((long)tuning.writeBufferMiB() << 20)
                    .setMaxWriteBufferNumber(tuning.maxWriteBuffers()).setMaxBackgroundJobs(tuning.backgroundJobs())
                    .setMaxOpenFiles(tuning.maxOpenFiles()).setCompressionType(CompressionType.NO_COMPRESSION)
                    .setTableFormatConfig(new BlockBasedTableConfig().setBlockCache(cache));
            var transactions = new TransactionDBOptions(); allocated.addFirst(transactions);
            writes = new WriteOptions(); allocated.addFirst(writes);
            writes.setSync(true).setDisableWAL(false);
            database = TransactionDB.open(options, transactions, config.location().toString()); allocated.addFirst(database);
            resources = List.copyOf(allocated);
        } catch (RocksDBException | RuntimeException | LinkageError e) {
            for (var resource : allocated) try { resource.close(); } catch (RuntimeException cleanup) { e.addSuppressed(cleanup); }
            throw new StorageException("Cannot open RocksDB; verify native platform support and directory access", e);
        }
    }
    protected BackendTransaction openTransaction(Mode mode) {
        var reads = new ReadOptions().setVerifyChecksums(true);
        final org.rocksdb.Transaction transaction;
        try { transaction = mode == Mode.WRITE ? database.beginTransaction(writes) : null; }
        catch (RuntimeException e) { reads.close(); throw new StorageException("Cannot begin RocksDB transaction", e); }
        return new BackendTransaction() {
            public byte[] get(byte[] key) {
                try { return transaction == null ? database.get(reads, key) : transaction.get(reads, key); }
                catch (RocksDBException e) { throw failure(e); }
            }
            public void put(byte[] key, byte[] value) { try { transaction.put(key, value); } catch (RocksDBException e) { throw failure(e); } }
            public void delete(byte[] key) { try { transaction.delete(key); } catch (RocksDBException e) { throw failure(e); } }
            public CloseableIterator<Entry> range(byte[] lower, byte[] upper) {
                var iterator = transaction == null ? database.newIterator(reads) : transaction.getIterator(reads);
                try { iterator.seek(lower); }
                catch (RuntimeException e) { iterator.close(); throw new StorageException("RocksDB seek failed", e); }
                return new CloseableIterator<>() {
                    public boolean hasNext() {
                        if (iterator.isValid()) return Arrays.compareUnsigned(iterator.key(), upper) < 0;
                        try { iterator.status(); return false; } catch (RocksDBException e) { throw failure(e); }
                    }
                    public Entry next() {
                        if (!hasNext()) throw new NoSuchElementException();
                        var entry = new Entry(iterator.key(), iterator.value()); iterator.next(); return entry;
                    }
                    public void close() { iterator.close(); }
                };
            }
            public void commit() { try { transaction.commit(); } catch (RocksDBException e) { throw failure(e); } }
            public void rollback() { try { transaction.rollback(); } catch (RocksDBException e) { throw failure(e); } }
            public void close() { try { if (transaction != null) transaction.close(); } finally { reads.close(); } }
        };
    }
    protected void closeBackend(boolean failed) {
        RuntimeException problem = null;
        try { database.closeE(); } catch (RocksDBException e) { problem = failure(e); }
        finally {
            for (var resource : resources) try { resource.close(); }
            catch (RuntimeException e) { if (problem == null) problem = new StorageException("RocksDB resource close failed", e); else problem.addSuppressed(e); }
        }
        if (problem != null) throw problem;
    }
    private static StorageException failure(RocksDBException cause) { return new StorageException("RocksDB operation failed: " + cause.getStatus(), cause); }
}
