package io.euphorya.cluster;

import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;

/** Launch with a node-specific properties file; secrets are read from files. */
public final class ClusterMain {
    private ClusterMain() {}
    public static void main(String[] args)throws Exception {
        if(args.length==2&&args[0].equals("--initialize")){ClusterNode.initialize(ClusterConfiguration.load(Path.of(args[1])));return;}
        if(args.length!=1)throw new IllegalArgumentException("Usage: ClusterMain [--initialize] <node.properties>");
        var config=ClusterConfiguration.load(Path.of(args[0]));
        try(var node=new ClusterNode(config)){
            var stopped=new CountDownLatch(1);
            var hook=new Thread(()->{node.close();stopped.countDown();},"euphorya-cluster-shutdown");
            Runtime.getRuntime().addShutdownHook(hook);
            try{node.start();System.out.println("{\"event\":\"cluster_started\",\"node\":\""+config.node()+"\",\"httpPort\":"+node.address().getPort()+"}");stopped.await();}
            finally{try{Runtime.getRuntime().removeShutdownHook(hook);}catch(IllegalStateException shutdown){/* shutdown owns the hook */}}
        }
    }
}
