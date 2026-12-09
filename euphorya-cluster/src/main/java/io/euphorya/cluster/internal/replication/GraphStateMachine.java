package io.euphorya.cluster.internal.replication;

import io.euphorya.cluster.ClusterConfiguration;
import io.euphorya.cluster.internal.protocol.*;
import io.euphorya.cluster.internal.telemetry.ClusterTelemetry;
import io.euphorya.model.*;
import io.euphorya.rdf.store.IndexedRdfStore;
import io.euphorya.source.*;
import io.euphorya.storage.*;
import org.apache.ratis.io.MD5Hash;
import org.apache.ratis.protocol.*;
import org.apache.ratis.server.RaftServer;
import org.apache.ratis.server.protocol.TermIndex;
import org.apache.ratis.server.storage.*;
import org.apache.ratis.statemachine.TransactionContext;
import org.apache.ratis.statemachine.impl.*;
import org.apache.ratis.thirdparty.com.google.protobuf.ByteString;
import org.apache.ratis.util.MD5FileUtil;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.security.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/** One replicated database state machine. Graph bytes and receipts share one durable commit.
 * The local materialization is rebuilt from verified checkpoints plus committed log replay.
 */
public final class GraphStateMachine extends BaseStateMachine {
    private static final byte[] COUNT={(byte)0x70,0}, RECEIPT_PREFIX={(byte)0x71};
    private static final int SNAPSHOT_MAGIC=0x45505331;
    private final ClusterConfiguration config;
    private final ClusterTelemetry telemetry;
    private final SimpleStateMachineStorage snapshots=new SimpleStateMachineStorage();
    private final ReentrantReadWriteLock handles=new ReentrantReadWriteLock(true);
    private final byte[] fingerprint;
    private volatile KeyValueStore bytes;
    private volatile IndexedRdfStore graph;
    private volatile boolean failed,paused=true;
    private volatile long receipts;
    private volatile Runnable failureListener=()->{};
    private Path materialization;
    public GraphStateMachine(ClusterConfiguration config,ClusterTelemetry telemetry) {
        this.config=config;this.telemetry=telemetry;
        try {
            fingerprint=MessageDigest.getInstance("SHA-256").digest(("v1|"+config.group()+"|"+config.peers()+"|"+config.server().maxQuads()+"|"+
                config.server().inferenceProfile()+"|"+config.maxCommandBytes()+"|"+config.maxReceipts()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }catch(NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
    }
    public byte[] envelope(byte[] command){byte[] result=new byte[32+command.length];System.arraycopy(fingerprint,0,result,0,32);System.arraycopy(command,0,result,32,command.length);return result;}
    public void onFailure(Runnable listener){failureListener=Objects.requireNonNull(listener);}
    private void quarantine(long index){if(!failed){failed=true;telemetry.applyFailures.increment();event("member_quarantined",index);failureListener.run();}}
    @Override public void notifyLogFailed(Throwable cause,org.apache.ratis.proto.RaftProtos.LogEntryProto entry){quarantine(entry==null?-1:entry.getIndex());}
    @Override public void initialize(RaftServer server,RaftGroupId group,RaftStorage storage)throws IOException{
        super.initialize(server,group,storage);snapshots.init(storage);
        materialization=storage.getStorageDir().getStateMachineDir().toPath().resolve("materialized");reinitialize();
    }
    @Override public SimpleStateMachineStorage getStateMachineStorage(){return snapshots;}
    @Override public synchronized void pause(){paused=true;}
    @Override public synchronized void reinitialize()throws IOException {
        handles.writeLock().lock();
        try {
            paused=true;
            if(graph!=null){graph.close();graph=null;bytes=null;}
            if(Files.exists(materialization))try(var paths=Files.walk(materialization)){for(var path:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(path);}
            Files.createDirectories(materialization);
            Path location=materialization.resolve(config.server().storeBackend().equals("rocksdb")?"data":"data.mv.db");
            bytes=StorageProviders.discover().open(config.server().storeBackend(),new StorageConfig(location,config.server().storeCacheMiB(),
                new MaintenancePolicy(config.server().compactionEnabled(),config.server().compactionIdleMillis(),config.server().compactionSliceMillis())));
            var snapshot=snapshots.loadLatestSnapshot();
            if(snapshot!=null){restore(snapshot);setLastAppliedTermIndex(snapshot.getTermIndex());telemetry.restores.increment();}
            else setLastAppliedTermIndex(TermIndex.valueOf(0,-1));
            graph=new IndexedRdfStore(bytes,config.server().maxQuads(),applyBudget(),config.server().inferenceProfile(),config.group().toString());
            try(var tx=bytes.begin(KeyValueStore.Mode.READ)){receipts=tx.get(COUNT).map(v->ByteBuffer.wrap(v).getLong()).orElse(0L);}
            failed=false;paused=false;
            event("materialization_ready",applied());
        }catch(Throwable failure){failed=true;if(bytes!=null)try{bytes.close();}catch(RuntimeException cleanup){failure.addSuppressed(cleanup);}graph=null;bytes=null;throw new IOException("Cannot initialize replicated graph",failure);}
        finally{handles.writeLock().unlock();}
    }
    private static QueryBudget applyBudget(){return new QueryBudget(256L<<20,0,Instant.MAX,()->false);}
    @Override public synchronized CompletableFuture<Message> applyTransaction(TransactionContext context){
        long started=System.nanoTime();
        var entry=context.getLogEntry();
        try {
            ensureHealthy();
            byte[] payload=entry.getStateMachineLogEntry().getLogData().toByteArray();
            if(payload.length<32||payload.length>config.maxCommandBytes()+32||!MessageDigest.isEqual(fingerprint,Arrays.copyOf(payload,32)))
                throw new IllegalStateException("Replicated protocol/configuration mismatch");
            if(payload.length==33&&payload[32]==0){
                updateLastAppliedTermIndex(entry.getTerm(),entry.getIndex());
                return CompletableFuture.completedFuture(Message.valueOf(ByteString.copyFrom(ByteBuffer.allocate(8).putLong(entry.getIndex()).array())));
            }
            var command=MutationCodec.decode(Arrays.copyOfRange(payload,32,payload.length),config.maxCommandBytes());
            Receipt prior=receipt(command.id());Receipt outcome;
            if(prior!=null){
                if(prior.matches(command.digest())){telemetry.duplicates.increment();outcome=prior;}
                else {telemetry.conflicts.increment();outcome=new Receipt(409,false,0,entry.getIndex(),command.digest());}
            }else if(config.maxReceipts()>0&&receiptCount()>=config.maxReceipts()){
                telemetry.overloaded.increment();outcome=new Receipt(507,false,0,entry.getIndex(),command.digest());
            }else {
                var result=new Receipt[1];
                try {
                    graph.applyWithMetadata(command.changes(),applyBudget(),(tx,mutation)->{
                        result[0]=new Receipt(200,mutation.graphExisted(),mutation.revision(),entry.getIndex(),command.digest());
                        putReceipt(tx,command.id(),result[0]);
                    });
                    receipts++;telemetry.mutations.increment();outcome=result[0];
                }catch(RdfGraphStore.GraphAlreadyExists rejected){outcome=reject(command,409,entry.getIndex());}
                catch(RdfGraphStore.MissingGraph rejected){outcome=reject(command,404,entry.getIndex());}
                catch(RdfGraphStore.LimitExceeded rejected){outcome=reject(command,507,entry.getIndex());}
            }
            updateLastAppliedTermIndex(entry.getTerm(),entry.getIndex());
            return CompletableFuture.completedFuture(Message.valueOf(ByteString.copyFrom(outcome.encode())));
        }catch(Throwable failure){
            quarantine(entry.getIndex());
            return CompletableFuture.failedFuture(new IOException("Replicated graph apply failed; member quarantined",failure));
        }finally{telemetry.elapsed(ClusterTelemetry.Phase.APPLY,started);}
    }
    private Receipt reject(MutationCodec.Command command,int status,long index){
        var outcome=new Receipt(status,false,graph.revision(),index,command.digest());
        try(var tx=bytes.begin(KeyValueStore.Mode.WRITE)){putReceipt(tx,command.id(),outcome);tx.commit();}
        receipts++;
        return outcome;
    }
    private void putReceipt(KeyValueStore.Transaction tx,String id,Receipt receipt){
        tx.put(receiptKey(id),receipt.encode());
        long count=tx.get(COUNT).map(v->ByteBuffer.wrap(v).getLong()).orElse(0L);
        tx.put(COUNT,ByteBuffer.allocate(8).putLong(Math.incrementExact(count)).array());
    }
    private static byte[] receiptKey(String id){byte[] text=id.getBytes(java.nio.charset.StandardCharsets.US_ASCII);var key=new byte[text.length+1];key[0]=RECEIPT_PREFIX[0];System.arraycopy(text,0,key,1,text.length);return key;}
    public Receipt receipt(String id){
        handles.readLock().lock();try{ensureHealthy();try(var tx=bytes.begin(KeyValueStore.Mode.READ)){return tx.get(receiptKey(id)).map(Receipt::decode).orElse(null);}}
        finally{handles.readLock().unlock();}
    }
    public long receiptCount(){
        return receipts;
    }
    public RdfGraphStore.Snapshot snapshot(boolean inference,QueryBudget budget){
        handles.readLock().lock();boolean acquired=false;
        try{ensureHealthy();budget.check();var pinned=graph.snapshot(inference,budget);acquired=true;
            return new RdfGraphStore.Snapshot(pinned.dataset(),pinned.quads(),pinned.graphs(),pinned.revision(),()->{try{pinned.close();}finally{handles.readLock().unlock();}});
        }finally{if(!acquired)handles.readLock().unlock();}
    }
    @Override public CompletableFuture<Message> query(Message request){
        try {ensureHealthy();if(!request.getContent().toStringUtf8().equals("fence"))throw new IllegalArgumentException("Unknown read operation");
            return CompletableFuture.completedFuture(Message.valueOf(ByteString.copyFrom(ByteBuffer.allocate(8).putLong(applied()).array())));
        }catch(RuntimeException failure){return CompletableFuture.failedFuture(failure);}
    }
    @Override public synchronized void notifyTermIndexUpdated(long term,long index){if(!failed)super.notifyTermIndexUpdated(term,index);}
    @Override public void notifyLeaderChanged(RaftGroupMemberId member,RaftPeerId leader){telemetry.leaderChanges.increment();event("leader_changed_to_"+leader,applied());}
    public long applied(){var last=getLastAppliedTermIndex();return last==null?-1:last.getIndex();}
    public boolean healthy(){return !failed&&!paused&&graph!=null;}
    private void ensureHealthy(){if(!healthy())throw new IllegalStateException("Member state unavailable");}
    @Override public synchronized long takeSnapshot()throws IOException {
        long started=System.nanoTime();
        ensureHealthy();var last=getLastAppliedTermIndex();if(last==null||last.getIndex()<0)return -1;
        Path target=snapshots.getSnapshotFile(last.getTerm(),last.getIndex()).toPath();Path temporary=target.resolveSibling(target.getFileName()+".pending");
        handles.readLock().lock();
        try {
            try(var tx=bytes.begin(KeyValueStore.Mode.READ);
                var raw=FileChannel.open(temporary,StandardOpenOption.CREATE,StandardOpenOption.TRUNCATE_EXISTING,StandardOpenOption.WRITE);
                var out=new DataOutputStream(new BufferedOutputStream(java.nio.channels.Channels.newOutputStream(raw)))){
                out.writeInt(SNAPSHOT_MAGIC);out.write(fingerprint);out.writeLong(last.getTerm());out.writeLong(last.getIndex());
                try(var cursor=tx.range(new byte[0],new byte[]{(byte)0xff})){
                    while(cursor.hasNext()){var entry=cursor.next();byte[] key=entry.key(),value=entry.value();out.writeInt(key.length);out.write(key);out.writeInt(value.length);out.write(value);}
                }
                out.writeInt(-1);out.flush();raw.force(true);
            }
            // Publish the verified data file last. An interrupted checkpoint cannot leave a
            // newer checksum-less data file masking the previous recoverable checkpoint.
            var digest=MD5FileUtil.computeMd5ForFile(temporary.toFile());
            MD5FileUtil.saveMD5File(target.toFile(),digest);
            try(var checksum=FileChannel.open(MD5FileUtil.getDigestFileForFile(target.toFile()).toPath(),StandardOpenOption.WRITE)){checksum.force(true);}
            try(var dir=FileChannel.open(target.getParent(),StandardOpenOption.READ)){dir.force(true);}
            Files.move(temporary,target,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            try(var dir=FileChannel.open(target.getParent(),StandardOpenOption.READ)){dir.force(true);}
            snapshots.updateLatestSnapshot(new SingleFileSnapshotInfo(new FileInfo(target,digest),last.getTerm(),last.getIndex()));
            telemetry.snapshots.increment();telemetry.snapshotBytes.add(Files.size(target));event("checkpoint_complete",last.getIndex());return last.getIndex();
        }catch(IOException|RuntimeException failure){telemetry.snapshotFailures.increment();event("checkpoint_failed",last.getIndex());throw failure;}
        finally{handles.readLock().unlock();Files.deleteIfExists(temporary);telemetry.elapsed(ClusterTelemetry.Phase.CHECKPOINT,started);}
    }
    private void restore(SingleFileSnapshotInfo snapshot)throws IOException {
        Path source=snapshot.getFile().getPath();
        CheckpointIntegrity.verify(source,snapshot.getFile().getFileDigest());
        try(var in=new DataInputStream(new BufferedInputStream(Files.newInputStream(source)))){
            if(in.readInt()!=SNAPSHOT_MAGIC||!MessageDigest.isEqual(in.readNBytes(32),fingerprint))throw new IOException("Checkpoint protocol/configuration mismatch");
            if(in.readLong()!=snapshot.getTerm()||in.readLong()!=snapshot.getIndex())throw new IOException("Checkpoint position mismatch");
            boolean done=false;
            while(!done){
                try(var tx=bytes.begin(KeyValueStore.Mode.WRITE)){
                    for(int i=0;i<256;i++){
                        int length=in.readInt();if(length==-1){done=true;break;}
                        byte[] key=field(in,length);byte[] value=field(in,in.readInt());tx.put(key,value);
                    }
                    tx.commit();
                }
            }
            if(in.read()!=-1)throw new IOException("Trailing checkpoint bytes");
        }
    }
    private byte[] field(DataInputStream in,int length)throws IOException{if(length<0||length>config.maxCommandBytes())throw new IOException("Invalid checkpoint field");byte[] bytes=in.readNBytes(length);if(bytes.length!=length)throw new EOFException();return bytes;}
    @Override public void close()throws IOException{
        paused=true;handles.writeLock().lock();try{if(graph!=null)graph.close();graph=null;bytes=null;super.close();}finally{handles.writeLock().unlock();}
    }
    private void event(String event,long index){System.getLogger(getClass().getName()).log(System.Logger.Level.INFO,"{\"event\":\""+event+"\",\"node\":\""+config.node()+"\",\"index\":"+index+"}");}
}
