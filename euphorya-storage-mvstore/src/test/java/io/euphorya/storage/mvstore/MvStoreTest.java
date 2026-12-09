package io.euphorya.storage.mvstore;

import io.euphorya.storage.KeyValueStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.ArrayList;
import static io.euphorya.storage.KeyValueStore.Mode.*;
import static org.junit.jupiter.api.Assertions.*;

class MvStoreTest {
    @TempDir Path directory;
    @Test void commitPersistsAndCloseRollsBackWholeTransaction() {
        Path file = directory.resolve("data.mv.db");
        try (var store = new MvStoreKeyValueStore(file)) {
            try (var tx = store.begin(WRITE)) { tx.put(new byte[]{1}, new byte[]{7}); tx.commit(); }
            try (var tx = store.begin(WRITE)) {
                tx.put(new byte[]{1}, new byte[]{8}); tx.put(new byte[]{2}, new byte[]{9});
            }
        }
        try (var store = new MvStoreKeyValueStore(file); var tx = store.begin(READ)) {
            assertArrayEquals(new byte[]{7}, tx.get(new byte[]{1}).orElseThrow());
            assertTrue(tx.get(new byte[]{2}).isEmpty());
        }
    }
    @Test void byteRangesAreUnsignedAndExclusiveAndValuesAreCopied() {
        try (var store = new MvStoreKeyValueStore(directory.resolve("range.mv.db"))) {
            byte[] value = {42};
            try (var tx = store.begin(WRITE)) {
                for (int i : new int[]{0, 127, 128, 255}) tx.put(new byte[]{(byte)i}, value);
                value[0] = 99; tx.commit();
            }
            try (var tx = store.begin(READ); var cursor = tx.range(new byte[]{127}, new byte[]{(byte)255})) {
                var keys = new ArrayList<Integer>();
                while (cursor.hasNext()) {
                    var entry = cursor.next(); keys.add(Byte.toUnsignedInt(entry.key()[0]));
                    assertEquals(42, entry.value()[0]);
                }
                assertEquals(java.util.List.of(127,128), keys);
                var copy = tx.get(new byte[]{0}).orElseThrow(); copy[0] = 3;
                assertEquals(42, tx.get(new byte[]{0}).orElseThrow()[0]);
                assertThrows(IllegalStateException.class, () -> tx.delete(new byte[]{0}));
                assertThrows(IllegalStateException.class, () -> store.begin(WRITE));
            }
        }
    }
    @Test void deleteRollbackAndCursorLifetime() {
        try (var store = new MvStoreKeyValueStore(directory.resolve("life.mv.db"))) {
            try (var tx = store.begin(WRITE)) { tx.put(new byte[]{1}, new byte[]{2}); tx.commit(); }
            try (var tx = store.begin(WRITE)) { tx.delete(new byte[]{1}); }
            var tx = store.begin(READ);
            assertTrue(tx.get(new byte[]{1}).isPresent());
            var cursor = tx.range(new byte[]{0}, new byte[]{2}); tx.close();
            assertThrows(IllegalStateException.class, cursor::hasNext);
            cursor.close();
        }
    }
    @Test void cardinalityUsesExclusiveUnsignedBoundsAndLegacyFilesRemainReadable() {
        for(boolean legacy: new boolean[]{false,true}) {
            var file=directory.resolve("count-"+legacy+".mv");
            if(legacy)try(var raw=new org.h2.mvstore.MVStore.Builder().fileName(file.toString()).open()) {
                var map=raw.<String,byte[]>openMap("bytes-v0");map.put("80",new byte[]{9});raw.commit();
            }
            try(var store=new MvStoreKeyValueStore(file)) {
                try(var tx=store.begin(WRITE)){for(int k:new int[]{1,5,128,254})tx.put(new byte[]{(byte)k},new byte[]{9});tx.commit();}
                try(var tx=store.begin(READ)) {
                    assertEquals(4,tx.rangeCardinality(new byte[]{0},new byte[]{(byte)255}).orElseThrow());
                    assertEquals(2,tx.rangeCardinality(new byte[]{2},new byte[]{(byte)254}).orElseThrow());
                    assertEquals(1,tx.rangeCardinality(new byte[]{(byte)128},new byte[]{(byte)129}).orElseThrow());
                    assertEquals(0,tx.rangeCardinality(new byte[]{6},new byte[]{127}).orElseThrow());
                }
            }
            try(var store=new MvStoreKeyValueStore(file);var tx=store.begin(READ)){assertEquals(4,tx.rangeCardinality(new byte[]{0},new byte[]{(byte)255}).orElseThrow());}
        }
    }
    @Test void lazyCompactionReclaimsChurnWithoutChangingCommittedValues() throws Exception {
        var file=directory.resolve("compact.mv");
        var config=new io.euphorya.storage.StorageConfig(file,8,new io.euphorya.storage.MaintenancePolicy(true,100,25));
        try(var store=new MvStoreKeyValueStore(config)) {
            for(int generation=0;generation<30;generation++)try(var tx=store.begin(WRITE)) {
                for(int key=0;key<2000;key++){byte[] value=new byte[128];java.util.Arrays.fill(value,(byte)generation);tx.put(java.nio.ByteBuffer.allocate(4).putInt(key).array(),value);}tx.commit();
            }
            long initial=java.nio.file.Files.size(file);
            long until=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(8);
            while((java.nio.file.Files.size(file)>=initial||store.maintenanceStats().steps()==0)&&System.nanoTime()<until)Thread.sleep(25);
            assertTrue(java.nio.file.Files.size(file)<initial,"Idle compaction should reclaim obsolete pages");
            assertTrue(store.maintenanceStats().steps()>0);assertEquals(0,store.maintenanceStats().failures());
            try(var tx=store.begin(READ)){assertEquals(29,tx.get(java.nio.ByteBuffer.allocate(4).putInt(1999).array()).orElseThrow()[0]);}
        }
        try(var store=new MvStoreKeyValueStore(file);var tx=store.begin(READ)){assertEquals(29,tx.get(java.nio.ByteBuffer.allocate(4).putInt(0).array()).orElseThrow()[0]);}
    }
}
