package io.euphorya.cluster;

import com.sun.net.httpserver.HttpExchange;
import io.euphorya.algebra.QueryRequest;
import io.euphorya.cluster.internal.protocol.*;
import io.euphorya.cluster.internal.replication.GraphStateMachine;
import io.euphorya.cluster.internal.replication.ReadFences;
import io.euphorya.cluster.internal.telemetry.ClusterTelemetry;
import io.euphorya.engine.EuphoryaEngine;
import io.euphorya.model.RdfChange;
import io.euphorya.server.*;
import io.euphorya.source.*;
import org.apache.ratis.RaftConfigKeys;
import org.apache.ratis.client.*;
import org.apache.ratis.conf.*;
import org.apache.ratis.grpc.*;
import org.apache.ratis.protocol.*;
import org.apache.ratis.retry.RetryPolicies;
import org.apache.ratis.rpc.SupportedRpcType;
import org.apache.ratis.server.*;
import org.apache.ratis.server.storage.RaftStorage;
import org.apache.ratis.thirdparty.com.google.protobuf.ByteString;
import org.apache.ratis.util.*;
import java.io.*;
import java.nio.*;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Fixed three-member replicated RDF database with quorum-fenced local query execution. */
public final class ClusterNode implements RyaHttpServer.Sessions {
    private final ClusterConfiguration config;
    private final ClusterTelemetry telemetry=new ClusterTelemetry();
    private final GraphStateMachine state;
    private final RaftServer raft;
    private final RaftClient client;
    private final RaftGroupId group;
    private final AtomicBoolean closed=new AtomicBoolean();
    private final AtomicInteger active=new AtomicInteger();
    private final Semaphore checkpoints=new Semaphore(1);
    private final ThreadPoolExecutor writeCalls;
    private final Semaphore memoryAdmission;
    private final ReadFences readFences;
    private RyaHttpServer http;
    public ClusterNode(ClusterConfiguration config)throws IOException {
        this.config=config;Files.createDirectories(config.directory());
        long heap=Runtime.getRuntime().maxMemory();
        if(heap<(512L<<20))throw new IllegalArgumentException("Cluster requires at least a 512 MiB Java heap");
        int slots=(int)Math.min(config.server().maxConcurrentQueries(),heap/3/config.server().memoryBytes());
        if(slots<1)throw new IllegalArgumentException("Query memory budget exceeds one third of heap");
        memoryAdmission=new Semaphore(slots);
        writeCalls=new ThreadPoolExecutor(0,config.server().maxConcurrentQueries(),30,TimeUnit.SECONDS,new SynchronousQueue<>(),
            Thread.ofPlatform().daemon(true).name("euphorya-consensus-write-",0).factory(),new ThreadPoolExecutor.AbortPolicy());
        if(!Files.exists(config.directory().resolve("cluster.identity")))throw new IOException("Node is not initialized; run ClusterMain --initialize <config> once");
        persistIdentity(config);
        if(Files.exists(config.directory().resolve("started"))){
            boolean metadata=false;
            Path logs=config.directory().resolve("raft");
            if(Files.exists(logs))try(var paths=Files.walk(logs)){metadata=paths.anyMatch(p->p.getFileName().toString().equals("raft-meta"));}
            if(!metadata)throw new IOException("Consensus metadata is missing from a previously started member; automatic rebootstrap is forbidden");
        }
        group=RaftGroupId.valueOf(config.group());
        var peers=config.peers().entrySet().stream().map(e->RaftPeer.newBuilder().setId(e.getKey()).setAddress(e.getValue()).build()).toList();
        var raftGroup=RaftGroup.valueOf(group,peers);
        var properties=new RaftProperties();RaftConfigKeys.Rpc.setType(properties,SupportedRpcType.GRPC);
        RaftServerConfigKeys.setStorageDir(properties,List.of(config.directory().resolve("raft").toFile()));
        RaftServerConfigKeys.Read.setOption(properties,RaftServerConfigKeys.Read.Option.LINEARIZABLE);
        RaftServerConfigKeys.Read.setTimeout(properties,TimeDuration.valueOf(config.timeoutMillis(),TimeUnit.MILLISECONDS));
        RaftServerConfigKeys.Rpc.setTimeoutMin(properties,TimeDuration.valueOf(800,TimeUnit.MILLISECONDS));
        RaftServerConfigKeys.Rpc.setTimeoutMax(properties,TimeDuration.valueOf(1500,TimeUnit.MILLISECONDS));
        // Group adjacent appends while acknowledging only the durable flushed prefix.
        RaftServerConfigKeys.Log.setForceSyncNum(properties,128);
        RaftServerConfigKeys.Log.setQueueElementLimit(properties,128);
        RaftServerConfigKeys.Log.setQueueByteLimit(properties,SizeInBytes.valueOf(32L<<20));
        RaftServerConfigKeys.Log.Appender.setBufferByteLimit(properties,SizeInBytes.valueOf(config.maxCommandBytes()+(1<<20)));
        RaftServerConfigKeys.Log.Appender.setBufferElementLimit(properties,128);
        RaftServerConfigKeys.Log.Appender.setSnapshotChunkSizeMax(properties,SizeInBytes.valueOf(1L<<20));
        RaftServerConfigKeys.Log.setWriteBufferSize(properties,SizeInBytes.valueOf(config.maxCommandBytes()+(2L<<20)));
        RaftServerConfigKeys.Log.setUnsafeFlushEnabled(properties,false);
        RaftServerConfigKeys.Log.setSegmentCacheNumMax(properties,2);
        RaftServerConfigKeys.Log.setSegmentCacheSizeMax(properties,SizeInBytes.valueOf(16L<<20));
        RaftServerConfigKeys.Snapshot.setAutoTriggerEnabled(properties,true);
        RaftServerConfigKeys.Snapshot.setAutoTriggerThreshold(properties,config.snapshotEntries());
        RaftServerConfigKeys.Snapshot.setRetentionFileNum(properties,2);
        GrpcConfigKeys.Server.setPort(properties,Integer.parseInt(config.peers().get(config.node()).split(":")[1]));
        GrpcConfigKeys.setMessageSizeMax(properties,SizeInBytes.valueOf(config.maxCommandBytes()+(2<<20)));
        RaftClientConfigKeys.Rpc.setRequestTimeout(properties,TimeDuration.valueOf(Math.min(1500,config.timeoutMillis()),TimeUnit.MILLISECONDS));
        var parameters=new Parameters();
        if(config.certificate()!=null){
            var tls=new GrpcTlsConfig(config.privateKey().toFile(),config.certificate().toFile(),config.ca().toFile(),true);
            GrpcConfigKeys.TLS.setConf(parameters,tls);
            GrpcConfigKeys.Server.setTlsConf(parameters,tls);GrpcConfigKeys.Client.setTlsConf(parameters,tls);GrpcConfigKeys.Admin.setTlsConf(parameters,tls);
        }
        state=new GraphStateMachine(config,telemetry);
        raft=RaftServer.newBuilder().setServerId(RaftPeerId.valueOf(config.node())).setGroup(raftGroup).setProperties(properties)
            .setParameters(parameters).setStateMachine(state).setOption(RaftStorage.StartupOption.RECOVER).build();
        client=RaftClient.newBuilder().setRaftGroup(raftGroup).setProperties(properties).setParameters(parameters)
            .setRetryPolicy(RetryPolicies.retryUpToMaximumCountWithFixedSleep(4,TimeDuration.valueOf(100,TimeUnit.MILLISECONDS))).build();
        readFences=new ReadFences(()->{
            Future<RaftClientReply> proposal;
            try{proposal=writeCalls.submit(()->client.io().send(Message.valueOf(ByteString.copyFrom(state.envelope(new byte[]{0})))));}
            catch(RejectedExecutionException full){telemetry.overloaded.increment();throw new ServiceFailure(503,"Read-fence proposal capacity exhausted");}
            var reply=await(proposal,false);byte[] data=reply.getMessage().getContent().toByteArray();
            if(data.length!=8)throw new ServiceFailure(503,"Invalid read barrier response");return ByteBuffer.wrap(data).getLong();
        },config.server().maxConcurrentQueries()+8);
        state.onFailure(()->{
            var stop=new Thread(()->{try{raft.close();}catch(IOException failure){System.getLogger(getClass().getName()).log(System.Logger.Level.ERROR,"Failed to stop quarantined consensus member");}},"euphorya-quarantine");
            stop.setDaemon(true);stop.start();
        });
    }
    private static void persistIdentity(ClusterConfiguration c)throws IOException {
        Path manifest=c.directory().resolve("cluster.identity");
        String identity="v1\n"+c.group()+"\n"+c.node()+"\n"+c.peers()+"\n"+c.server().maxQuads()+"\n"+c.server().inferenceProfile()+"\n"+c.maxCommandBytes()+"\n"+c.maxReceipts()+"\n";
        try(var out=FileChannel.open(manifest,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE)){
            var bytes=ByteBuffer.wrap(identity.getBytes(StandardCharsets.UTF_8));while(bytes.hasRemaining())out.write(bytes);out.force(true);
            try(var dir=FileChannel.open(c.directory(),StandardOpenOption.READ)){dir.force(true);}
        }catch(FileAlreadyExistsException existing){if(!Files.readString(manifest).equals(identity))throw new IOException("Persisted cluster identity/configuration differs; refusing to reinterpret data");}
    }
    /** Explicit initial admission. A missing disk is never automatically initialized on restart. */
    public static void initialize(ClusterConfiguration config)throws IOException{
        Files.createDirectories(config.directory());
        if(Files.exists(config.directory().resolve("cluster.identity")))throw new IOException("Node already initialized");
        try(var files=Files.list(config.directory())){if(files.findAny().isPresent())throw new IOException("Initialization requires an empty node directory");}
        persistIdentity(config);
    }
    public void start()throws IOException {
        try{
            raft.start();
            try(var marker=FileChannel.open(config.directory().resolve("started"),StandardOpenOption.CREATE,StandardOpenOption.WRITE)){marker.force(true);}
            try(var directory=FileChannel.open(config.directory(),StandardOpenOption.READ)){directory.force(true);}
            http=new RyaHttpServer(config.server(),this);http.start();
        }
        catch(IOException|RuntimeException failure){close();throw failure;}
    }
    public java.net.InetSocketAddress address(){return http.address();}
    private long fence(){
        long started=System.nanoTime();
        try {
        if(closed.get()||!state.healthy())throw new ServiceFailure(503,"Member unavailable");
        long deadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(config.timeoutMillis());
        try {
            long index=readFences.acquire().get(config.timeoutMillis(),TimeUnit.MILLISECONDS);
            while(state.applied()<index){
                if(!state.healthy()||System.nanoTime()>=deadline)throw new ServiceFailure(503,"Local replica has not applied read fence");
                Thread.sleep(1);
            }
            return index;
        }catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new ServiceFailure(503,"Read fence interrupted");}
        catch(ExecutionException|TimeoutException|CancellationException unavailable){throw new ServiceFailure(503,"Read quorum unavailable");}
        }finally{telemetry.elapsed(ClusterTelemetry.Phase.READ_FENCE,started);}
    }
    private RaftClientReply await(Future<RaftClientReply> future,boolean mutation){
        try{var reply=future.get(config.timeoutMillis(),TimeUnit.MILLISECONDS);if(!reply.isSuccess())throw new IOException("Consensus request rejected");return reply;}
        catch(InterruptedException interrupted){Thread.currentThread().interrupt();future.cancel(true);if(mutation)telemetry.unknown.increment();throw new ServiceFailure(503,mutation?"UNKNOWN: resolve or retry the same Idempotency-Key":"Read quorum unavailable");}
        catch(ExecutionException|TimeoutException|IOException failure){future.cancel(true);if(mutation)telemetry.unknown.increment();throw new ServiceFailure(503,mutation?"UNKNOWN: resolve or retry the same Idempotency-Key":"Read quorum unavailable");}
    }
    @Override public RyaHttpServer.Session open(QueryBudget budget){
        if(closed.get()||!state.healthy())throw new ServiceFailure(503,"Member unavailable");
        active.incrementAndGet();
        return new RyaHttpServer.Session(){
            RdfGraphStore.Snapshot pinned;boolean mode,done;long index=-1;
            public EuphoryaEngine engine(){return engine(false);}
            public EuphoryaEngine engine(boolean inference){return new EuphoryaEngine(snapshot(inference).dataset());}
            public RdfGraphStore.Snapshot snapshot(boolean inference){
                if(done)throw new IllegalStateException("Session closed");
                if(pinned!=null&&mode!=inference)throw new IllegalStateException("Inference mode already pinned");
                if(pinned==null){budget.check();index=fence();budget.check();pinned=state.snapshot(inference,budget);mode=inference;}return pinned;
            }
            public RdfGraphStore.MutationResult apply(List<RdfChange> changes){return apply(changes,UUID.randomUUID().toString());}
            public RdfGraphStore.MutationResult apply(List<RdfChange> changes,String id){
                if(done||pinned!=null)throw new IllegalStateException("Mutation requires a fresh session");
                budget.check();
                if(freeBytes()<config.minimumFreeBytes()){telemetry.overloaded.increment();throw new ServiceFailure(507,"Disk reserve reached; mutation not submitted");}
                byte[] data=MutationCodec.encode(id,changes,config.maxCommandBytes());
                long started=System.nanoTime();RaftClientReply reply;
                try{
                    Future<RaftClientReply> call;
                    try{call=writeCalls.submit(()->client.io().send(Message.valueOf(ByteString.copyFrom(state.envelope(data)))));}
                    catch(RejectedExecutionException full){telemetry.overloaded.increment();throw new ServiceFailure(503,"Consensus capacity exhausted; mutation not submitted");}
                    reply=await(call,true);
                }
                finally{telemetry.elapsed(ClusterTelemetry.Phase.CONSENSUS_WRITE,started);}
                var receipt=Receipt.decode(reply.getMessage().getContent().toByteArray());index=receipt.index();
                if(receipt.status()!=200)throw new ServiceFailure(receipt.status(),switch(receipt.status()){
                    case 404 -> "Graph does not exist";
                    case 409 -> "Mutation conflict: key payload differs or graph already exists";
                    default -> "Mutation resource or durable receipt capacity exhausted";
                });
                return new RdfGraphStore.MutationResult(receipt.graphExisted(),receipt.revision());
            }
            public Map<String,String> responseHeaders(){return index<0?Map.of():Map.of(pinned==null?"X-Euphorya-Commit-Index":"X-Euphorya-Read-Fence",Long.toString(index),"X-Euphorya-Database",config.group().toString());}
            public void close(){if(!done){done=true;try{if(pinned!=null)pinned.close();}finally{active.decrementAndGet();}}}
        };
    }
    @Override public boolean tryAdmit(){boolean accepted=memoryAdmission.tryAcquire();if(!accepted)telemetry.overloaded.increment();return accepted;}
    @Override public void releaseAdmission(){memoryAdmission.release();}
    @Override public boolean control(HttpExchange exchange)throws IOException {
        var values=exchange.getRequestHeaders().get("Authorization");
        String auth=values==null||values.size()!=1?null:values.getFirst();
        byte[] actual=(auth==null?"":auth).getBytes(StandardCharsets.UTF_8);
        if(!MessageDigest.isEqual(actual,("Bearer "+config.token()).getBytes(StandardCharsets.UTF_8))){
            exchange.getResponseHeaders().set("WWW-Authenticate","Bearer");reply(exchange,401,"text/plain","Authentication required\n");return true;
        }
        String path=exchange.getRequestURI().getPath();if(!path.startsWith("/_cluster/"))return false;
        String method=exchange.getRequestMethod();
        if(!method.equals(path.equals("/_cluster/checkpoint")?"POST":"GET")){reply(exchange,405,"text/plain","Method not allowed\n");return true;}
        switch(path){
            case "/_cluster/live" -> reply(exchange,closed.get()?503:200,"application/json","{\"live\":"+!closed.get()+"}");
            case "/_cluster/ready" -> {long index=fence();reply(exchange,200,"application/json","{\"ready\":true,\"index\":"+index+"}");}
            case "/_cluster/status" -> reply(exchange,200,"application/json",status());
            case "/_cluster/metrics" -> reply(exchange,200,"text/plain; version=0.0.4",metrics());
            case "/_cluster/checkpoint" -> {
                if(!checkpoints.tryAcquire())throw new ServiceFailure(503,"Checkpoint already running");
                try{long index=state.takeSnapshot();reply(exchange,200,"application/json","{\"snapshotIndex\":"+index+"}");}
                finally{checkpoints.release();}
            }
            default -> {
                if(path.startsWith("/_cluster/transactions/")){
                    String id=path.substring("/_cluster/transactions/".length());if(!id.matches("[A-Za-z0-9_-]{1,96}"))throw new ServiceFailure(400,"Invalid transaction identity");
                    fence();var receipt=state.receipt(id);
                    reply(exchange,receipt==null?404:200,"application/json",receipt==null?"{\"state\":\"UNRESOLVED\"}":
                        "{\"state\":\""+(receipt.status()==200?"COMMITTED":"REJECTED")+"\",\"status\":"+receipt.status()+",\"index\":"+receipt.index()+",\"revision\":"+receipt.revision()+"}");
                }else reply(exchange,404,"text/plain","Unknown control endpoint\n");
            }
        }
        return true;
    }
    private long freeBytes(){try{return Files.getFileStore(config.directory()).getUsableSpace();}catch(IOException unavailable){return 0;}}
    private String status(){
        String role="UNAVAILABLE",leader="";
        try{var info=raft.getDivision(group).getInfo();role=info.getCurrentRole().name();leader=Objects.toString(info.getLeaderId(),"");}catch(IOException unavailable){/* retain telemetry during quarantine */}
        var last=state.getLastAppliedTermIndex();
        return "{\"node\":\""+config.node()+"\",\"database\":\""+config.group()+"\",\"role\":\""+role+"\",\"leader\":\""+leader+"\",\"healthy\":"+state.healthy()+",\"appliedIndex\":"+state.applied()+",\"term\":"+(last==null?0:last.getTerm())+",\"receipts\":"+state.receiptCount()+"}";
    }
    private String metrics(){
        boolean leader=false;long committed=-1;
        try{var division=raft.getDivision(group);leader=division.getInfo().isLeader();committed=division.getRaftLog().getLastCommittedIndex();}catch(IOException unavailable){/* telemetry remains available */}
        var last=state.getLastAppliedTermIndex();var snapshot=state.getLatestSnapshot();
        return telemetry.render(state.applied(),last==null?0:last.getTerm(),leader,state.healthy(),state.receiptCount(),freeBytes(),active.get(),snapshot==null?-1:snapshot.getIndex(),committed);
    }
    @Override public void observe(String method,String path,int status,long nanos){telemetry.request(status,nanos);}
    private static void reply(HttpExchange exchange,int code,String contentType,String value)throws IOException{
        byte[] body=value.getBytes(StandardCharsets.UTF_8);exchange.getResponseHeaders().set("Content-Type",contentType);exchange.getResponseHeaders().set("Cache-Control","no-store");exchange.sendResponseHeaders(code,body.length);exchange.getResponseBody().write(body);
    }
    @Override public void close(){
        if(!closed.compareAndSet(false,true))return;
        if(http!=null)http.close();
        readFences.close();
        writeCalls.shutdownNow();
        try{client.close();}catch(IOException failure){System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING,"Client shutdown failed");}
        try{raft.close();}catch(IOException failure){System.getLogger(getClass().getName()).log(System.Logger.Level.ERROR,"Consensus shutdown failed");}
    }
}
