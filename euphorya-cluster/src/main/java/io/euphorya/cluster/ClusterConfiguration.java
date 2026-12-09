package io.euphorya.cluster;

import io.euphorya.server.ServerConfiguration;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** Fixed-membership database. Reconfiguration requires an explicit future protocol. */
public record ClusterConfiguration(UUID group, String node, SortedMap<String,String> peers, Path directory,
        String token, boolean trustedNetwork, Path certificate, Path privateKey, Path ca,
        int timeoutMillis, int maxCommandBytes, int maxReceipts, int snapshotEntries,
        long minimumFreeBytes, ServerConfiguration server) {
    public ClusterConfiguration {
        Objects.requireNonNull(group); peers=Collections.unmodifiableSortedMap(new TreeMap<>(peers));
        directory=directory.toAbsolutePath().normalize();
        if (!node.matches("[a-zA-Z0-9_-]{1,48}") || !peers.containsKey(node) || peers.size()!=3)
            throw new IllegalArgumentException("Require exactly three peers, including this node");
        var addresses=new HashSet<String>();
        peers.forEach((id,address) -> {
            if(!id.matches("[a-zA-Z0-9_-]{1,48}") || !address.matches("[a-zA-Z0-9.-]+:[0-9]{1,5}") || !addresses.add(address))
                throw new IllegalArgumentException("Invalid or duplicate peer address");
            int port=Integer.parseInt(address.substring(address.lastIndexOf(':')+1));
            if(port<1024||port>65535)throw new IllegalArgumentException("Invalid peer port");
        });
        if(token.length()<32 || token.length()>256 || !token.matches("[A-Za-z0-9_-]+"))throw new IllegalArgumentException("Token file requires 32..256 URL-safe characters");
        if(!trustedNetwork && (certificate==null||privateKey==null||ca==null))throw new IllegalArgumentException("Peer mutual TLS required unless trusted-network=true is explicit");
        if ((certificate==null)!=(privateKey==null) || (certificate==null)!=(ca==null))throw new IllegalArgumentException("Supply certificate, private-key and ca together");
        if(timeoutMillis<1000||timeoutMillis>60000||maxCommandBytes<1024||maxCommandBytes>(16<<20)||maxReceipts<0||snapshotEntries<10||minimumFreeBytes<0)
            throw new IllegalArgumentException("Invalid cluster resource bounds");
        if(server.timeoutSeconds()*1000L<timeoutMillis || !server.sourceFile().isBlank() || !server.enrichmentFile().isBlank() || !server.storePath().isBlank())
            throw new IllegalArgumentException("Cluster owns persistence; source.file, enrichment and store.path are unavailable; request timeout must cover consensus timeout");
        if(server.maxRequestBytes()>maxCommandBytes/4)throw new IllegalArgumentException("Cluster command limit must be at least four times HTTP request limit");
    }
    public static ClusterConfiguration load(Path file) throws IOException {
        var properties=new Properties();try(var reader=Files.newBufferedReader(file)){properties.load(reader);}
        var serverProperties=new Properties();
        for(String key:properties.stringPropertyNames())if(!key.startsWith("cluster."))serverProperties.setProperty(key,properties.getProperty(key));
        var known=Set.of("group","node","peers","directory","token-file","trusted-network","certificate","private-key","ca","timeout-ms","max-command-bytes","max-receipts","snapshot-entries","minimum-free-bytes");
        for(String key:properties.stringPropertyNames())if(key.startsWith("cluster.")&&!known.contains(key.substring(8)))throw new IllegalArgumentException("Unknown cluster setting: "+key);
        var peers=new TreeMap<String,String>();
        for(String item:required(properties,"peers").split(",")){
            String[] pair=item.trim().split("=",-1);
            if(pair.length!=2||peers.putIfAbsent(pair[0],pair[1])!=null)throw new IllegalArgumentException("Invalid peer list");
        }
        String trusted=properties.getProperty("cluster.trusted-network","false");
        if(!trusted.equals("true")&&!trusted.equals("false"))throw new IllegalArgumentException("Invalid trusted-network boolean");
        return new ClusterConfiguration(UUID.fromString(required(properties,"group")),required(properties,"node"),peers,
            Path.of(required(properties,"directory")),Files.readString(Path.of(required(properties,"token-file"))).strip(),Boolean.parseBoolean(trusted),
            path(properties,"certificate"),path(properties,"private-key"),path(properties,"ca"),number(properties,"timeout-ms",5000),
            number(properties,"max-command-bytes",8<<20),number(properties,"max-receipts",0),number(properties,"snapshot-entries",1000),
            Long.parseLong(properties.getProperty("cluster.minimum-free-bytes","268435456")),ServerConfiguration.from(serverProperties));
    }
    private static String required(Properties p,String key){String value=p.getProperty("cluster."+key);if(value==null||value.isBlank())throw new IllegalArgumentException("Missing cluster."+key);return value;}
    private static int number(Properties p,String key,int fallback){return Integer.parseInt(p.getProperty("cluster."+key,Integer.toString(fallback)));}
    private static Path path(Properties p,String key){String value=p.getProperty("cluster."+key);return value==null?null:Path.of(value);}
}
