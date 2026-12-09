package io.euphorya.cluster;

import io.euphorya.cluster.internal.replication.ReadFences;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ReadFencesTest {
    @Test void arrivalAfterSubmissionCannotReuseInFlightBarrier()throws Exception{
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);var sequence=new AtomicInteger();
        try(var fences=new ReadFences(()->{
            int next=sequence.incrementAndGet();if(next==1){entered.countDown();try{if(!release.await(5,TimeUnit.SECONDS))throw new AssertionError("release timeout");}catch(InterruptedException e){throw new AssertionError(e);}}return next;
        },2)){
            var first=fences.acquire();assertTrue(entered.await(5,TimeUnit.SECONDS));
            var later=fences.acquire();release.countDown();assertEquals(1,first.get(5,TimeUnit.SECONDS));assertEquals(2,later.get(5,TimeUnit.SECONDS));
            assertEquals(3,fences.acquire().get(5,TimeUnit.SECONDS));
        }
    }
    @Test void failureAndCloseDoNotLeaveReaderFuturesHanging()throws Exception{
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        var fences=new ReadFences(()->{entered.countDown();try{release.await();}catch(InterruptedException ignored){Thread.currentThread().interrupt();}throw new IllegalStateException("fault");},1);
        var first=fences.acquire();assertTrue(entered.await(5,TimeUnit.SECONDS));var pending=fences.acquire();
        assertThrows(ExecutionException.class,()->fences.acquire().get(5,TimeUnit.SECONDS));
        fences.close();assertThrows(CancellationException.class,first::join);assertThrows(CancellationException.class,pending::join);release.countDown();
    }
}
