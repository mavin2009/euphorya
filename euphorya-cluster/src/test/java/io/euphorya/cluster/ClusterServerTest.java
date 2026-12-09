package io.euphorya.cluster;

import io.euphorya.server.ServerConfiguration;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Real Raft and HTTP servers; cloud qualification adds independent machines and network faults. */
class ClusterServerTest {
    @TempDir Path directory;
    private final ClusterNode[] nodes=new ClusterNode[3];
    private final ClusterConfiguration[] configurations=new ClusterConfiguration[3];
    private final HttpClient client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private static final String TOKEN="test-credential-0000000000000000000000";
    @AfterEach void close(){for(var node:nodes)if(node!=null)node.close();}
    private static int port()throws Exception{try(var socket=new java.net.ServerSocket(0)){return socket.getLocalPort();}}
    private HttpResponse<String> call(int node,String method,String path,String body,String key)throws Exception{
        var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+nodes[node].address().getPort()+path)).timeout(Duration.ofSeconds(12))
            .header("Authorization","Bearer "+TOKEN);
        if(key!=null)request.header("Idempotency-Key",key);
        if(method.equals("POST"))request.header("Content-Type",path.contains("update")?"application/sparql-update":body.startsWith("[]")?"text/turtle":"application/n-triples");
        return client.send(request.method(method,HttpRequest.BodyPublishers.ofString(body)).build(),HttpResponse.BodyHandlers.ofString());
    }
    private void ready(int n)throws Exception{
        long until=System.nanoTime()+Duration.ofSeconds(25).toNanos();String last="";
        while(System.nanoTime()<until){try{var result=call(n,"GET","/_cluster/ready","",null);last=result.body();if(result.statusCode()==200)return;}catch(Exception failure){last=failure.toString();}Thread.sleep(100);}
        fail("Node not ready: "+n+" "+last);
    }
    private HttpResponse<String> mutation(int node,String data,String key)throws Exception {
        HttpResponse<String> result=null;
        for(int attempt=0;attempt<8;attempt++){
            result=call(node,"POST","/web.rya/loadrdf",data,key);
            if(result.statusCode()!=503)return result;Thread.sleep(150);
        }
        return result;
    }
    private String query(int n,String query)throws Exception {
        var result=call(n,"GET","/web.rya/queryrdf?query.resultformat=json&query="+URLEncoder.encode(query,java.nio.charset.StandardCharsets.UTF_8),"",null);
        assertEquals(200,result.statusCode(),result.body());return result.body();
    }
    @Test @Timeout(180) void quorumFailoverDedupCheckpointAndWholeClusterRestart()throws Exception{
        System.setProperty("org.slf4j.simpleLogger.defaultLogLevel","warn");
        var peers=new TreeMap<String,String>();var ports=new HashSet<Integer>();
        for(int i=0;i<3;i++){int port;do{port=port();}while(!ports.add(port));peers.put("n"+i,"127.0.0.1:"+port);}
        UUID database=UUID.randomUUID();
        for(int i=0;i<3;i++){
            var properties=new Properties();properties.setProperty("server.port","0");properties.setProperty("query.timeout-seconds","15");properties.setProperty("server.max-concurrent-queries","8");
            properties.setProperty("store.backend",System.getProperty("euphorya.cluster.test.backend","mvstore"));
            configurations[i]=new ClusterConfiguration(database,"n"+i,peers,directory.resolve("n"+i),TOKEN,true,null,null,null,2000,8<<20,10000,10,0,ServerConfiguration.from(properties));
            ClusterNode.initialize(configurations[i]);
            nodes[i]=new ClusterNode(configurations[i]);nodes[i].start();
        }
        for(int i=0;i<3;i++)ready(i);
        var unauthorized=client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+nodes[0].address().getPort()+"/_cluster/status")).GET().build(),HttpResponse.BodyHandlers.ofString());
        assertEquals(401,unauthorized.statusCode());
        String data="<urn:alice> <urn:knows> <urn:bob> .\n<urn:bob> <urn:city> <urn:city1> .\n<urn:city1> <urn:state> <urn:state1> .\n<urn:alice> <urn:age> \"42\"^^<http://www.w3.org/2001/XMLSchema#integer> .\n";
        assertEquals(204,mutation(0,data,"initial").statusCode());
        String complex="SELECT ?a ?state ?age WHERE { ?a <urn:knows> ?b . ?b <urn:city> ?city . ?city <urn:state> ?state . OPTIONAL { ?a <urn:age> ?age } FILTER(?age > 40) } ORDER BY ?a";
        for(int i=0;i<3;i++){String result=query(i,complex);assertTrue(result.contains("urn:state1"),result);assertTrue(result.contains("42"),result);}
        String blank="[] <urn:unique> \"one\" .";
        var first=mutation(1,blank,"blank");assertEquals(204,first.statusCode(),first.body());
        var duplicate=mutation(2,blank,"blank");assertEquals(204,duplicate.statusCode(),duplicate.body());
        assertEquals(first.headers().firstValue("X-Euphorya-Commit-Index"),duplicate.headers().firstValue("X-Euphorya-Commit-Index"));
        assertEquals(409,mutation(0,"<urn:other> <urn:p> <urn:o> .","blank").statusCode());
        assertTrue(call(2,"GET","/_cluster/transactions/blank","",null).body().contains("COMMITTED"));
        assertEquals(400,call(0,"POST","/web.rya/loadrdf","not RDF","malformed").statusCode());
        for(int i=0;i<15;i++)assertEquals(204,mutation(i%3,"<urn:item"+i+"> <urn:p> <urn:o> .","item"+i).statusCode());
        String expected=query(0,"SELECT ?s ?p ?o WHERE { ?s ?p ?o } ORDER BY ?s ?p ?o");
        for(int i=0;i<3;i++)assertEquals(200,call(i,"POST","/_cluster/checkpoint","",null).statusCode());
        int leader=-1;
        for(int i=0;i<3;i++)if(call(i,"GET","/_cluster/status","",null).body().contains("\"role\":\"LEADER\""))leader=i;
        assertTrue(leader>=0);nodes[leader].close();int survivor=(leader+1)%3;ready(survivor);
        assertEquals(204,mutation(survivor,"<urn:after> <urn:failover> <urn:ok> .","after-failover").statusCode());
        nodes[leader]=new ClusterNode(configurations[leader]);nodes[leader].start();ready(leader);
        assertTrue(query(leader,"ASK { <urn:after> <urn:failover> <urn:ok> }").contains("true"));
        int isolated=survivor;
        for(int i=0;i<3;i++)if(i!=isolated)nodes[i].close();
        assertEquals(503,call(isolated,"GET","/_cluster/ready","",null).statusCode());
        var uncertain=call(isolated,"POST","/web.rya/loadrdf","<urn:uncertain> <urn:p> <urn:o> .","uncertain");assertEquals(503,uncertain.statusCode());assertTrue(uncertain.body().contains("UNKNOWN"));
        for(int i=0;i<3;i++)if(i!=isolated){nodes[i]=new ClusterNode(configurations[i]);nodes[i].start();}
        for(int i=0;i<3;i++)ready(i);
        assertEquals(204,mutation(isolated,"<urn:uncertain> <urn:p> <urn:o> .","uncertain").statusCode());
        String finalBag=query(0,"SELECT ?s ?p ?o WHERE { ?s ?p ?o } ORDER BY ?s ?p ?o");
        assertEquals(1,finalBag.split("\"bnode\"",-1).length-1,"Blank-node mutation must execute once");
        for(int i=0;i<3;i++)assertEquals(finalBag,query(i,"SELECT ?s ?p ?o WHERE { ?s ?p ?o } ORDER BY ?s ?p ?o"));
        for(int i=0;i<3;i++)nodes[i].close();
        for(int i=0;i<3;i++){nodes[i]=new ClusterNode(configurations[i]);nodes[i].start();}
        for(int i=0;i<3;i++){ready(i);assertEquals(finalBag,query(i,"SELECT ?s ?p ?o WHERE { ?s ?p ?o } ORDER BY ?s ?p ?o"));}
        assertEquals(204,mutation(2,blank,"blank").statusCode());
        String metrics=call(1,"GET","/_cluster/metrics","",null).body();
        assertTrue(metrics.contains("euphorya_cluster_restores_total 1"),metrics);
        assertTrue(metrics.contains("euphorya_cluster_apply_failures_total 0"),metrics);
        assertTrue(metrics.contains("euphorya_cluster_apply_lag"),metrics);
        nodes[2].close();
        try(var paths=Files.walk(configurations[2].directory().resolve("raft"))){
            for(var path:paths.filter(p->p.getFileName().toString().equals("raft-meta")).toList())Files.delete(path);
        }
        assertThrows(java.io.IOException.class,()->new ClusterNode(configurations[2]),"Lost voting metadata must never silently bootstrap");
    }
}
