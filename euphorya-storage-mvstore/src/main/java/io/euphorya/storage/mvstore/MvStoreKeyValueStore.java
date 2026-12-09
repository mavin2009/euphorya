package io.euphorya.storage.mvstore;

import io.euphorya.model.CloseableIterator;
import io.euphorya.storage.*;
import io.euphorya.storage.support.LockedKeyValueStore;
import org.h2.mvstore.MVMap;
import org.h2.mvstore.MVStore;
import java.nio.file.Path;
import java.util.*;

/** Binary unsigned keys for new stores; existing hex-key maps remain readable without migration. */
public final class MvStoreKeyValueStore extends LockedKeyValueStore {
    private static final HexFormat HEX = HexFormat.of();
    private final MVStore store;
    private final MVMap<String, byte[]> legacy;
    private final MVMap<byte[], byte[]> binary;
    public MvStoreKeyValueStore(Path file) { this(StorageConfig.local(file)); }
    public MvStoreKeyValueStore(StorageConfig config) {
        MVStore opened = null;
        try {
            opened = new MVStore.Builder().fileName(config.location().toString()).cacheSize(config.cacheMiB()).autoCommitDisabled().open();
            if(opened.hasMap("bytes-v0")&&opened.hasMap("bytes-v1"))throw new IllegalStateException("Ambiguous key/value map format");
            if(opened.hasMap("bytes-v0")){legacy=opened.openMap("bytes-v0");binary=null;}
            else {legacy=null;binary=opened.openMap("bytes-v1",new MVMap.Builder<byte[],byte[]>()
                    .keyType(org.h2.mvstore.type.ByteArrayDataType.INSTANCE).valueType(org.h2.mvstore.type.ByteArrayDataType.INSTANCE));}
            opened.commit(); store = opened;
            startMaintenance(config.maintenance());
        } catch (RuntimeException e) {
            if (opened != null) try { opened.closeImmediately(); } catch (RuntimeException cleanup) { e.addSuppressed(cleanup); }
            throw new StorageException("Cannot open MVStore", e);
        }
    }
    @Override public Map<String,Long> diagnostics(){try(var ignored=begin(Mode.READ)){return Map.of("file.bytes",store.getFileStore().size(),"chunks.live-percent",(long)store.getFileStore().getChunksFillRate());}}
    @Override protected boolean compactStep(int millis,java.util.function.BooleanSupplier cancelled){
        if(cancelled.getAsBoolean()||store.getFileStore().getChunksFillRate()>=80)return false;
        store.compactFile(millis);store.sync();
        return store.getFileStore().getChunksFillRate()<80;
    }
    protected BackendTransaction openTransaction(Mode mode) {
        return new BackendTransaction() {
            public byte[] get(byte[] key) { try { return binary!=null?binary.get(key):legacy.get(HEX.formatHex(key)); } catch (RuntimeException e) { throw failure(e); } }
            public void put(byte[] key, byte[] value) { try { if(binary!=null)binary.put(key,value);else legacy.put(HEX.formatHex(key), value); } catch (RuntimeException e) { throw failure(e); } }
            public void delete(byte[] key) { try { if(binary!=null)binary.remove(key);else legacy.remove(HEX.formatHex(key)); } catch (RuntimeException e) { throw failure(e); } }
            public OptionalLong rangeCardinality(byte[] lower,byte[] upper){
                try{
                    long lo=binary!=null?binary.getKeyIndex(lower):legacy.getKeyIndex(HEX.formatHex(lower));
                    long hi=binary!=null?binary.getKeyIndex(upper):legacy.getKeyIndex(HEX.formatHex(upper));
                    return OptionalLong.of((hi>=0?hi:-hi-1)-(lo>=0?lo:-lo-1));
                }catch(RuntimeException e){throw failure(e);}
            }
            public CloseableIterator<Entry> range(byte[] lower, byte[] upper) {
                try{return binary!=null?cursor(binary,lower,upper,Arrays::compareUnsigned,k->k)
                        :cursor(legacy,HEX.formatHex(lower),HEX.formatHex(upper),String::compareTo,HEX::parseHex);}
                catch(RuntimeException e){throw failure(e);}
            }
            public void commit() { try { store.commit(); store.sync(); } catch (RuntimeException e) { throw failure(e); } }
            public void rollback() { try { store.rollback(); } catch (RuntimeException e) { throw failure(e); } }
            public void close() {}
        };
    }
    private static <K> CloseableIterator<Entry> cursor(MVMap<K,byte[]> map,K lo,K hi,Comparator<K> order,java.util.function.Function<K,byte[]> decode){
        var cursor=map.cursor(lo);
        return new CloseableIterator<>(){
            K next;boolean done;
            public boolean hasNext(){
                try{
                    if(next==null&&!done){if(cursor.hasNext()){K candidate=cursor.next();if(order.compare(candidate,hi)<0)next=candidate;else done=true;}else done=true;}
                    return next!=null;
                }catch(RuntimeException e){throw failure(e);}
            }
            public Entry next(){
                if(!hasNext())throw new NoSuchElementException();K key=next;next=null;
                try{return new Entry(decode.apply(key),cursor.getValue());}catch(RuntimeException e){throw failure(e);}
            }
            public void close(){next=null;done=true;}
        };
    }
    protected void closeBackend(boolean failed) {
        try { if (failed) store.closeImmediately(); else store.close(); } catch (RuntimeException e) { throw failure(e); }
    }
    private static StorageException failure(RuntimeException e) { return new StorageException("MVStore operation failed", e); }
}
