package io.euphorya.storage;

import io.euphorya.model.CloseableIterator;
import io.euphorya.storage.support.LockedKeyValueStore;
import org.junit.jupiter.api.Test;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.junit.jupiter.api.Assertions.*;

class MaintenanceTest {
    static final class Store extends LockedKeyValueStore {
        final CountDownLatch entered=new CountDownLatch(1),finished=new CountDownLatch(1);
        final AtomicBoolean inside=new AtomicBoolean(),overlap=new AtomicBoolean();
        final boolean concurrentReads;
        final CountDownLatch release;
        Store(){this(false,null);}
        Store(boolean concurrentReads,CountDownLatch release){this.concurrentReads=concurrentReads;this.release=release;startMaintenance(new MaintenancePolicy(true,50,1000));}
        protected boolean maintenanceAllowsConcurrentReads(){return concurrentReads;}
        protected boolean compactStep(int millis,java.util.function.BooleanSupplier cancelled){
            inside.set(true);entered.countDown();try{
                if(release!=null){try{release.await();}catch(InterruptedException e){Thread.currentThread().interrupt();}}
                else while(!cancelled.getAsBoolean())Thread.onSpinWait();return false;
            }
            finally{inside.set(false);finished.countDown();}
        }
        protected BackendTransaction openTransaction(Mode mode){if(inside.get())overlap.set(true);return new BackendTransaction(){
            public byte[] get(byte[] key){return null;}public void put(byte[] key,byte[] value){}public void delete(byte[] key){}
            public CloseableIterator<Entry> range(byte[] lo,byte[] hi){throw new UnsupportedOperationException();}
            public void commit(){}public void rollback(){}public void close(){}
        };}
        protected void closeBackend(boolean failed){assertFalse(inside.get());}
    }
    @Test void pinnedJobsDeferMaintenanceAndNewJobsCancelIt() throws Exception {
        try(var store=new Store()){
            try(var reader=store.begin(KeyValueStore.Mode.READ)){
                assertFalse(store.entered.await(180,TimeUnit.MILLISECONDS));
            }
            assertTrue(store.entered.await(3,TimeUnit.SECONDS));
            long start=System.nanoTime();try(var reader=store.begin(KeyValueStore.Mode.READ)){assertFalse(store.inside.get());}
            assertTrue(System.nanoTime()-start<TimeUnit.SECONDS.toNanos(1));assertTrue(store.finished.await(1,TimeUnit.SECONDS));assertFalse(store.overlap.get());
            assertTrue(store.maintenanceStats().deferred()>0);assertEquals(0,store.maintenanceStats().failures());
        }
    }
    @Test void safePhysicalMaintenanceDoesNotGateReadersWhileCancellationIsPending() throws Exception {
        var release=new CountDownLatch(1);var store=new Store(true,release);
        try(var executor=Executors.newSingleThreadExecutor()){
            try{
                assertTrue(store.entered.await(3,TimeUnit.SECONDS));
                var reader=executor.submit(()->{try(var tx=store.begin(KeyValueStore.Mode.READ)){return store.inside.get();}});
                assertTrue(reader.get(1,TimeUnit.SECONDS),"Reader should enter while physical maintenance is still active");
            }finally{release.countDown();store.close();}
        }
        assertTrue(store.overlap.get());assertEquals(0,store.maintenanceStats().failures());
    }
    @Test void closeCancelsAnActiveStepBeforeBackendDisposal() throws Exception {
        var store=new Store();assertTrue(store.entered.await(3,TimeUnit.SECONDS));store.close();assertTrue(store.finished.await(1,TimeUnit.SECONDS));
    }
}
