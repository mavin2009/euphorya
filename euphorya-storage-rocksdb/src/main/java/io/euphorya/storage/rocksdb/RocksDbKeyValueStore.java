package io.euphorya.storage.rocksdb;

import io.euphorya.model.CloseableIterator;
import io.euphorya.storage.*;
import io.euphorya.storage.support.LockedKeyValueStore;
import org.rocksdb.*;
import java.nio.file.Path;
import java.util.*;

/** Raw byte keys, atomic indexed write batches and synchronous WAL commits behind the shared contract. */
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
    private final RocksDB database;
    private final Object compactionGuard=new Object();
    private CompactRangeOptions activeCompaction;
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
            var limiter=new RateLimiter(64L<<20);allocated.addFirst(limiter);
            var bloom=new BloomFilter(10,false);allocated.addFirst(bloom);
            var options = new Options(); allocated.addFirst(options);
            options.setCreateIfMissing(true).setWriteBufferSize((long)tuning.writeBufferMiB() << 20)
                    .setMaxWriteBufferNumber(tuning.maxWriteBuffers()).setMaxBackgroundJobs(tuning.backgroundJobs())
                    .setMaxOpenFiles(tuning.maxOpenFiles()).setCompressionType(CompressionType.LZ4_COMPRESSION)
                    .setLevelCompactionDynamicLevelBytes(true).setRateLimiter(limiter).setBytesPerSync(1L<<20)
                    .setTableFormatConfig(new BlockBasedTableConfig().setBlockCache(cache).setFilterPolicy(bloom).setCacheIndexAndFilterBlocks(true)
                            .setIndexType(IndexType.kTwoLevelIndexSearch).setPartitionFilters(true)
                            .setMetadataBlockSize(4096).setPinTopLevelIndexAndFilter(true));
            writes = new WriteOptions(); allocated.addFirst(writes);
            writes.setSync(true).setDisableWAL(false);
            database = RocksDB.open(options, config.location().toString()); allocated.addFirst(database);
            resources = List.copyOf(allocated);
            startMaintenance(config.maintenance());
        } catch (RocksDBException | RuntimeException | LinkageError e) {
            for (var resource : allocated) try { resource.close(); } catch (RuntimeException cleanup) { e.addSuppressed(cleanup); }
            throw new StorageException("Cannot open RocksDB; verify native platform support and directory access", e);
        }
    }
    @Override public Map<String,Long> diagnostics(){
        try(var ignored=begin(Mode.READ)){
            var result=new TreeMap<String,Long>();
            for(String key:List.of("rocksdb.total-sst-files-size","rocksdb.live-sst-files-size","rocksdb.estimate-pending-compaction-bytes","rocksdb.num-running-compactions","rocksdb.num-running-flushes"))result.put(key,database.getLongProperty(key));
            return Map.copyOf(result);
        }catch(RocksDBException e){throw failure(e);}
    }
    @Override protected boolean maintenanceAllowsConcurrentReads(){return true;}
    @Override protected boolean cancelAtSliceDeadline(){return false;}
    @Override protected void cancelCompaction(){synchronized(compactionGuard){if(activeCompaction!=null)activeCompaction.setCanceled(true);}}
    @Override protected boolean compactStep(int millis,java.util.function.BooleanSupplier cancelled){
        // Normal growth is handled by rate-limited native level compaction. Idle maintenance
        // additionally rewrites a tombstone-heavy SST range; never request whole-database compaction.
        var files=database.getLiveFilesMetaData();
        var candidate=files.stream().filter(f->f.numDeletions()>0&&f.numDeletions()>f.numEntries()/10)
                .min(Comparator.comparingLong(SstFileMetaData::size));
        if(candidate.isEmpty()||cancelled.getAsBoolean())return false;
        var file=candidate.get();byte[] end=Arrays.copyOf(file.largestKey(),file.largestKey().length+1);
        var options=new CompactRangeOptions().setExclusiveManualCompaction(false).setAllowWriteStall(false).setMaxSubcompactions(1);
        synchronized(compactionGuard){activeCompaction=options;if(cancelled.getAsBoolean())options.setCanceled(true);}
        try{database.compactRange(database.getDefaultColumnFamily(),file.smallestKey(),end,options);return true;}
        catch(RocksDBException failure){
            var code=failure.getStatus().getCode();
            if(cancelled.getAsBoolean()&&(code==Status.Code.Incomplete||code==Status.Code.Aborted))return true;
            throw failure(failure);
        }finally{synchronized(compactionGuard){activeCompaction=null;options.close();}}
    }
    protected BackendTransaction openTransaction(Mode mode) {
        var reads = new ReadOptions().setVerifyChecksums(true);
        final WriteBatchWithIndex transaction;
        try { transaction = mode == Mode.WRITE ? new WriteBatchWithIndex(true) : null; }
        catch (RuntimeException e) { reads.close(); throw new StorageException("Cannot begin RocksDB transaction", e); }
        return new BackendTransaction() {
            public byte[] get(byte[] key) {
                try { return transaction == null ? database.get(reads, key) : transaction.getFromBatchAndDB(database, reads, key); }
                catch (RocksDBException e) { throw failure(e); }
            }
            public void put(byte[] key, byte[] value) { try { transaction.put(key, value); } catch (RocksDBException e) { throw failure(e); } }
            public void delete(byte[] key) { try { transaction.delete(key); } catch (RocksDBException e) { throw failure(e); } }
            public CloseableIterator<Entry> range(byte[] lower, byte[] upper) {
                var base=database.newIterator(reads);
                final RocksIterator iterator;
                try{iterator=transaction==null?base:transaction.newIteratorWithBase(base,reads);}
                catch(RuntimeException failure){base.close();throw failure;}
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
            public void commit() { try { database.write(writes,transaction); } catch (RocksDBException e) { throw failure(e); } }
            public void rollback() { transaction.clear(); }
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
