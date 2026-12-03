package io.euphorya.integration.storage;

import io.euphorya.storage.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static io.euphorya.storage.KeyValueStore.Mode.*;
import static org.junit.jupiter.api.Assertions.*;

/** Identical black-box contract against actual durable engines through ServiceLoader. */
class StorageContractIT {
    @TempDir Path directory;
    StorageConfig config(String backend) { return new StorageConfig(directory.resolve(backend.equals("mvstore") ? "data.mv.db" : "rocks"), 4); }
    KeyValueStore open(String backend) { return StorageProviders.discover().open(backend, config(backend)); }
    @Test void discoversBothOptionalProviders() {
        var providers = StorageProviders.discover().available();
        assertEquals(List.of("mvstore", "rocksdb"), providers.stream().map(StorageProvider.Descriptor::id).toList());
        assertFalse(providers.getFirst().nativeCode()); assertTrue(providers.getLast().nativeCode());
        assertEquals(StorageProvider.LocationKind.FILE, providers.getFirst().locationKind());
        assertEquals(StorageProvider.LocationKind.DIRECTORY, providers.getLast().locationKind());
    }
    @ParameterizedTest @ValueSource(strings = {"mvstore", "rocksdb"})
    void commitReopenRollbackAndReadYourWrites(String backend) {
        try (var store = open(backend)) {
            try (var tx = store.begin(WRITE)) {
                tx.put(new byte[]{1}, new byte[]{7}); tx.put(new byte[]{2}, new byte[0]);
                assertArrayEquals(new byte[]{7}, tx.get(new byte[]{1}).orElseThrow());
                try (var rows = tx.range(new byte[0], new byte[]{3})) {
                    assertEquals(1, rows.next().key()[0]); assertEquals(2, rows.next().key()[0]); assertFalse(rows.hasNext());
                }
                tx.commit();
            }
            try (var tx = store.begin(WRITE)) {
                tx.put(new byte[]{1}, new byte[]{8}); tx.delete(new byte[]{2}); tx.put(new byte[]{3}, new byte[]{9});
                assertTrue(tx.get(new byte[]{2}).isEmpty());
            }
        }
        try (var store = open(backend)) {
            try (var tx = store.begin(READ)) {
                assertArrayEquals(new byte[]{7}, tx.get(new byte[]{1}).orElseThrow());
                assertArrayEquals(new byte[0], tx.get(new byte[]{2}).orElseThrow()); assertTrue(tx.get(new byte[]{3}).isEmpty());
            }
            try (var tx = store.begin(WRITE)) { tx.delete(new byte[]{1}); tx.commit(); }
        }
        try (var store = open(backend); var tx = store.begin(READ)) { assertTrue(tx.get(new byte[]{1}).isEmpty()); }
    }
    @ParameterizedTest @ValueSource(strings = {"mvstore", "rocksdb"})
    void unsignedRangesAndDefensiveCopiesMatchIndependentOracle(String backend) {
        var expected = new TreeMap<byte[], byte[]>(Arrays::compareUnsigned);
        var random = new Random(2026);
        expected.put(new byte[0], new byte[0]);
        for (byte[] key : List.of(new byte[]{0}, new byte[]{127}, new byte[]{(byte)128}, new byte[]{(byte)255}, new byte[]{0,1}))
            expected.put(key, new byte[]{42});
        for (int i = 0; i < 100; i++) { byte[] key = new byte[3], value = new byte[8]; random.nextBytes(key); random.nextBytes(value); expected.put(key, value); }
        try (var store = open(backend)) {
            try (var tx = store.begin(WRITE)) {
                expected.forEach((k,v) -> { var key=k.clone(); var value=v.clone(); tx.put(key,value); Arrays.fill(key,(byte)0); Arrays.fill(value,(byte)0); }); tx.commit();
            }
            try (var tx = store.begin(READ)) {
                for (var lower : List.of(new byte[0], new byte[]{127}, new byte[]{(byte)128})) {
                    byte[] upper = {(byte)255,(byte)255,(byte)255,(byte)255};
                    var wanted = expected.subMap(lower,true,upper,false).entrySet().iterator();
                    byte[] lo=lower.clone(),hi=upper.clone();
                    try (var cursor=tx.range(lo,hi)) {
                        Arrays.fill(lo,(byte)255);Arrays.fill(hi,(byte)0);
                        while(cursor.hasNext()) {var entry=cursor.next();var oracle=wanted.next();assertArrayEquals(oracle.getKey(),entry.key());assertArrayEquals(oracle.getValue(),entry.value());
                            Arrays.fill(entry.key(),(byte)0);Arrays.fill(entry.value(),(byte)0);assertArrayEquals(oracle.getValue(),entry.value());}
                    }
                    assertFalse(wanted.hasNext());
                }
                var copy=tx.get(new byte[]{127}).orElseThrow();copy[0]=0;assertEquals(42,tx.get(new byte[]{127}).orElseThrow()[0]);
                try(var cursor=tx.range(new byte[]{127},new byte[]{127})){assertFalse(cursor.hasNext());assertThrows(NoSuchElementException.class,cursor::next);}
                assertThrows(IllegalArgumentException.class,()->tx.range(new byte[]{2},new byte[]{1}));
            }
        }
    }
    @ParameterizedTest @ValueSource(strings = {"mvstore", "rocksdb"})
    void ownershipReadOnlyAndNativeIteratorLifetime(String backend) throws Exception {
        var store=open(backend);
        var tx=store.begin(WRITE);tx.put(new byte[]{1},new byte[]{2});var cursor=tx.range(new byte[0],new byte[]{3});assertTrue(cursor.hasNext());
        assertThrows(IllegalStateException.class,()->tx.put(new byte[]{2},new byte[]{3}));
        assertThrows(IllegalStateException.class,()->store.begin(READ));assertThrows(IllegalStateException.class,store::close);
        try(var executor=Executors.newSingleThreadExecutor()) {
            executor.submit(()->{assertThrows(IllegalStateException.class,()->tx.get(new byte[]{1}));assertThrows(IllegalStateException.class,tx::close);assertThrows(IllegalStateException.class,cursor::close);}).get(5,TimeUnit.SECONDS);
        }
        tx.commit();tx.close();assertThrows(IllegalStateException.class,cursor::hasNext);cursor.close();
        try(var read=store.begin(READ)) {
            assertThrows(IllegalStateException.class,()->read.put(new byte[]{1},new byte[]{2}));
            assertThrows(IllegalStateException.class,()->read.delete(new byte[]{1}));read.commit();
        }
        store.close();store.close();assertThrows(IllegalStateException.class,()->store.begin(READ));
    }
    @ParameterizedTest @ValueSource(strings = {"mvstore", "rocksdb"})
    void concurrentReadersShareViewAndWriterWaits(String backend) throws Exception {
        try(var store=open(backend);var executor=Executors.newFixedThreadPool(2)) {
            try(var tx=store.begin(WRITE)){tx.put(new byte[]{1},new byte[]{1});tx.commit();}
            var read=store.begin(READ);
            try {
                assertEquals(1,executor.submit(()->{try(var other=store.begin(READ)){return (int)other.get(new byte[]{1}).orElseThrow()[0];}}).get(5,TimeUnit.SECONDS));
                var started=new CountDownLatch(1);
                var writer=executor.submit(()->{started.countDown();try(var tx=store.begin(WRITE)){tx.put(new byte[]{1},new byte[]{2});tx.commit();}});
                assertTrue(started.await(5,TimeUnit.SECONDS));assertThrows(TimeoutException.class,()->writer.get(100,TimeUnit.MILLISECONDS));
                assertEquals(1,read.get(new byte[]{1}).orElseThrow()[0]);read.close();writer.get(5,TimeUnit.SECONDS);
                try(var after=store.begin(READ)){assertEquals(2,after.get(new byte[]{1}).orElseThrow()[0]);}
            }finally{read.close();}
        }
    }
    @ParameterizedTest @ValueSource(strings = {"mvstore", "rocksdb"})
    void exclusiveOpenFailureDoesNotDamageOriginalHandle(String backend) {
        try(var store=open(backend)) {
            assertThrows(StorageException.class,()->open(backend));
            try(var tx=store.begin(WRITE)){tx.put(new byte[]{1},new byte[]{7});tx.commit();}
        }
        try(var store=open(backend);var tx=store.begin(READ)){assertEquals(7,tx.get(new byte[]{1}).orElseThrow()[0]);}
    }
    @ParameterizedTest @ValueSource(strings = {"mvstore", "rocksdb"})
    void successfulCommitSurvivesAbruptProcessExit(String backend) throws Exception {
        String java=Path.of(System.getProperty("java.home"),"bin","java").toString();
        String classpath=System.getProperty("surefire.test.class.path",System.getProperty("java.class.path"));
        var log=directory.resolve("child.log");
        var process=new ProcessBuilder(java,"--enable-native-access=ALL-UNNAMED","-cp",classpath,StorageCrashWriter.class.getName(),backend,config(backend).location().toString())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(process.waitFor(30,TimeUnit.SECONDS),"Storage child timed out");
            assertEquals(0,process.exitValue(),Files.readString(log));
        }finally{if(process.isAlive()){process.destroyForcibly();process.waitFor(5,TimeUnit.SECONDS);}}
        try(var store=open(backend);var tx=store.begin(READ)) {
            assertArrayEquals(new byte[]{7},tx.get(new byte[]{1}).orElseThrow());
            assertTrue(tx.get(new byte[]{2}).isEmpty());
        }
    }
}
