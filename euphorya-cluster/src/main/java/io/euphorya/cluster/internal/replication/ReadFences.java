package io.euphorya.cluster.internal.replication;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.LongSupplier;

/** Only readers registered before submission share a barrier. Completed/in-flight barriers
 * are never reused by later arrivals. One bounded queue and one coordinator per node.
 */
public final class ReadFences implements AutoCloseable {
    private final LongSupplier submit;
    private final int maximum;
    private final ScheduledExecutorService worker=Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon(true).name("euphorya-read-fences").factory());
    private final List<CompletableFuture<Long>> pending=new ArrayList<>();
    private List<CompletableFuture<Long>> running=List.of();
    private boolean scheduled,closed;
    public ReadFences(LongSupplier submit,int maximum){this.submit=submit;this.maximum=maximum;}
    public synchronized CompletableFuture<Long> acquire(){
        if(closed||pending.size()>=maximum)return CompletableFuture.failedFuture(new RejectedExecutionException("Read-fence capacity exhausted"));
        var result=new CompletableFuture<Long>();pending.add(result);
        if(!scheduled){scheduled=true;worker.schedule(this::flush,250,TimeUnit.MICROSECONDS);}
        return result;
    }
    private void flush(){
        List<CompletableFuture<Long>> readers;
        synchronized(this){if(closed)return;readers=List.copyOf(pending);pending.clear();scheduled=false;running=readers;}
        try{long index=submit.getAsLong();readers.forEach(f->f.complete(index));}
        catch(Throwable failure){readers.forEach(f->f.completeExceptionally(failure));}
        finally{synchronized(this){running=List.of();}}
    }
    @Override public synchronized void close(){
        closed=true;var failure=new CancellationException("Read-fence service closed");
        pending.forEach(f->f.completeExceptionally(failure));running.forEach(f->f.completeExceptionally(failure));pending.clear();worker.shutdownNow();
    }
}
