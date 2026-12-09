package io.euphorya.server;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Configurable web.rya endpoint profile. No legacy backend setting is silently ignored. */
public record ServerConfiguration(String host, int port, String contextPath, String queryPath, String formPath,
        String loadPath, int timeoutSeconds, long memoryBytes, int maxRequestBytes, int maxResponseBytes,
        int maxConcurrentQueries, boolean displayQueryPlan, String baseIri, String sourceFile,
        String sourceId, String sourceRelation, long discoveryBytes, String graphPath, String updatePath,
        boolean writesEnabled, boolean inferenceEnabled, String storePath, int maxQuads, io.euphorya.source.InferenceProfile inferenceProfile, String enrichmentFile, List<String> sourceKeyColumns, int storeCacheMiB, String storeBackend, boolean compactionEnabled, int compactionIdleMillis, int compactionSliceMillis) {
    public ServerConfiguration(String host, int port, String contextPath, String queryPath, String formPath,
        String loadPath, int timeoutSeconds, long memoryBytes, int maxRequestBytes, int maxResponseBytes,
        int maxConcurrentQueries, boolean displayQueryPlan, String baseIri, String sourceFile,
        String sourceId, String sourceRelation, long discoveryBytes, String graphPath, String updatePath,
        boolean writesEnabled, boolean inferenceEnabled, String storePath, int maxQuads) {
        this(host, port, contextPath, queryPath, formPath, loadPath, timeoutSeconds, memoryBytes, maxRequestBytes, maxResponseBytes, maxConcurrentQueries, displayQueryPlan, baseIri, sourceFile, sourceId, sourceRelation, discoveryBytes, graphPath, updatePath, writesEnabled, inferenceEnabled, storePath, maxQuads, io.euphorya.source.InferenceProfile.RDFS);
    }
    public ServerConfiguration(String host,int port,String contextPath,String queryPath,String formPath,
        String loadPath,int timeoutSeconds,long memoryBytes,int maxRequestBytes,int maxResponseBytes,
        int maxConcurrentQueries,boolean displayQueryPlan,String baseIri,String sourceFile,String sourceId,
        String sourceRelation,long discoveryBytes,String graphPath,String updatePath,boolean writesEnabled,
        boolean inferenceEnabled,String storePath,int maxQuads,io.euphorya.source.InferenceProfile inferenceProfile){
        this(host,port,contextPath,queryPath,formPath,loadPath,timeoutSeconds,memoryBytes,maxRequestBytes,maxResponseBytes,
                maxConcurrentQueries,displayQueryPlan,baseIri,sourceFile,sourceId,sourceRelation,discoveryBytes,graphPath,updatePath,
                writesEnabled,inferenceEnabled,storePath,maxQuads,inferenceProfile,"");
    }
    public ServerConfiguration(String host,int port,String contextPath,String queryPath,String formPath,
        String loadPath,int timeoutSeconds,long memoryBytes,int maxRequestBytes,int maxResponseBytes,
        int maxConcurrentQueries,boolean displayQueryPlan,String baseIri,String sourceFile,String sourceId,
        String sourceRelation,long discoveryBytes,String graphPath,String updatePath,boolean writesEnabled,
        boolean inferenceEnabled,String storePath,int maxQuads,io.euphorya.source.InferenceProfile inferenceProfile,String enrichmentFile){
        this(host,port,contextPath,queryPath,formPath,loadPath,timeoutSeconds,memoryBytes,maxRequestBytes,maxResponseBytes,
                maxConcurrentQueries,displayQueryPlan,baseIri,sourceFile,sourceId,sourceRelation,discoveryBytes,graphPath,updatePath,
                writesEnabled,inferenceEnabled,storePath,maxQuads,inferenceProfile,enrichmentFile,List.of());
    }
    public ServerConfiguration(String host,int port,String contextPath,String queryPath,String formPath,
        String loadPath,int timeoutSeconds,long memoryBytes,int maxRequestBytes,int maxResponseBytes,
        int maxConcurrentQueries,boolean displayQueryPlan,String baseIri,String sourceFile,String sourceId,
        String sourceRelation,long discoveryBytes,String graphPath,String updatePath,boolean writesEnabled,
        boolean inferenceEnabled,String storePath,int maxQuads,io.euphorya.source.InferenceProfile inferenceProfile,String enrichmentFile,List<String> sourceKeyColumns){
        this(host,port,contextPath,queryPath,formPath,loadPath,timeoutSeconds,memoryBytes,maxRequestBytes,maxResponseBytes,
                maxConcurrentQueries,displayQueryPlan,baseIri,sourceFile,sourceId,sourceRelation,discoveryBytes,graphPath,updatePath,
                writesEnabled,inferenceEnabled,storePath,maxQuads,inferenceProfile,enrichmentFile,sourceKeyColumns,64);
    }
    public ServerConfiguration(String host,int port,String contextPath,String queryPath,String formPath,
        String loadPath,int timeoutSeconds,long memoryBytes,int maxRequestBytes,int maxResponseBytes,
        int maxConcurrentQueries,boolean displayQueryPlan,String baseIri,String sourceFile,String sourceId,
        String sourceRelation,long discoveryBytes,String graphPath,String updatePath,boolean writesEnabled,
        boolean inferenceEnabled,String storePath,int maxQuads,io.euphorya.source.InferenceProfile inferenceProfile,String enrichmentFile,List<String> sourceKeyColumns,int storeCacheMiB){
        this(host,port,contextPath,queryPath,formPath,loadPath,timeoutSeconds,memoryBytes,maxRequestBytes,maxResponseBytes,
            maxConcurrentQueries,displayQueryPlan,baseIri,sourceFile,sourceId,sourceRelation,discoveryBytes,graphPath,updatePath,
            writesEnabled,inferenceEnabled,storePath,maxQuads,inferenceProfile,enrichmentFile,sourceKeyColumns,storeCacheMiB,"mvstore",true,5000,25);
    }
    private static final Set<String> KEYS = Set.of("server.host", "server.port", "server.context-path",
            "server.query-path", "server.form-path", "server.load-path", "query.timeout-seconds", "query.memory-bytes",
            "server.max-request-bytes", "server.max-response-bytes", "server.max-concurrent-queries",
            "rya.displayqueryplan", "source.namespace", "source.file", "source.id", "source.relation", "source.discovery-bytes", "server.graph-path", "server.update-path", "store.writes-enabled",
            "inference.enabled", "inference.profile", "store.path", "store.max-quads", "store.cache-mib", "store.backend", "store.compaction.enabled", "store.compaction.idle-ms", "store.compaction.slice-ms", "source.enrichment-file", "source.key-columns");
    public ServerConfiguration {
        if (host == null || host.isBlank()) throw new IllegalArgumentException("server.host is required");
        range(port, 0, 65535, "server.port");
        if ("/".equals(contextPath)) contextPath = "";
        path(contextPath, true); path(queryPath, false); path(formPath, false); path(loadPath, false);
        path(graphPath,false);path(updatePath,false);
        if (Set.of(queryPath, formPath, loadPath, graphPath, updatePath).size() != 5) throw new IllegalArgumentException("Endpoint paths must differ");
        range(timeoutSeconds, 1, 86400, "query.timeout-seconds");
        range(memoryBytes, 1, 1L << 40, "query.memory-bytes");
        range(maxRequestBytes, 1, 16L << 20, "server.max-request-bytes");
        range(maxResponseBytes, 1, 256L << 20, "server.max-response-bytes");
        range(maxConcurrentQueries, 1, 256, "server.max-concurrent-queries");
        range(discoveryBytes, 1, 1L << 40, "source.discovery-bytes");
        if (!java.net.URI.create(baseIri).isAbsolute()) throw new IllegalArgumentException("source.namespace must be absolute");
        Objects.requireNonNull(inferenceProfile); Objects.requireNonNull(sourceFile); Objects.requireNonNull(storePath);
        Objects.requireNonNull(enrichmentFile);
        sourceKeyColumns=List.copyOf(sourceKeyColumns);
        if(sourceKeyColumns.size()>64||sourceKeyColumns.stream().anyMatch(String::isBlank)
                ||new HashSet<>(sourceKeyColumns).size()!=sourceKeyColumns.size())
            throw new IllegalArgumentException("source.key-columns requires 1..64 distinct, nonempty column names");
        if(!sourceKeyColumns.isEmpty()&&sourceFile.isBlank())throw new IllegalArgumentException("source.key-columns requires source.file");
        if (!sourceFile.isBlank() && !storePath.isBlank() && enrichmentFile.isBlank()) throw new IllegalArgumentException("Combining source.file and store.path requires source.enrichment-file");
        if(!enrichmentFile.isBlank()&&sourceFile.isBlank())throw new IllegalArgumentException("Enrichment requires source.file");
        range(maxQuads,0,Integer.MAX_VALUE,"store.max-quads");
        range(storeCacheMiB,1,4096,"store.cache-mib");
        if(storeBackend==null||!storeBackend.matches("[a-z][a-z0-9-]*"))throw new IllegalArgumentException("Invalid store.backend");
        range(compactionIdleMillis,1,3600000,"store.compaction.idle-ms");range(compactionSliceMillis,1,1000,"store.compaction.slice-ms");
        if (sourceId == null || sourceId.isBlank() || sourceRelation == null || sourceRelation.isBlank())
            throw new IllegalArgumentException("Source id and relation are required");
    }
    private static void range(long value, long min, long max, String key) {
        if (value < min || value > max) throw new IllegalArgumentException("Invalid " + key);
    }
    private static void path(String value, boolean context) {
        if (context && "".equals(value)) return;
        if (value == null || !value.matches("/[A-Za-z0-9._/-]+") || value.endsWith("/")
                || Arrays.stream(value.split("/", -1)).skip(1).anyMatch(p -> p.isEmpty() || p.equals(".") || p.equals("..")))
            throw new IllegalArgumentException("Invalid endpoint/context path");
    }
    public String queryEndpoint() { return contextPath + queryPath; }
    public String formEndpoint() { return contextPath + formPath; }
    public String loadEndpoint() { return contextPath + loadPath; }
    public String graphEndpoint() { return contextPath + graphPath; }
    public String updateEndpoint() { return contextPath + updatePath; }
    public static ServerConfiguration defaults() { return from(new Properties()); }
    public static ServerConfiguration from(Properties properties) {
        for (String key : properties.stringPropertyNames()) if (!KEYS.contains(key)) {
            if (key.startsWith("instance.") || key.startsWith("mongo.") || key.startsWith("sc.") || key.startsWith("rya."))
                throw new IllegalArgumentException("Unsupported legacy backend/security setting: " + key
                        + "; configure an Euphorya source instead. Legacy storage and visibility semantics are not emulated.");
            throw new IllegalArgumentException("Unknown configuration key: " + key);
        }
        String display = properties.getProperty("rya.displayqueryplan", "false");
        if (!display.equalsIgnoreCase("true") && !display.equalsIgnoreCase("false"))
            throw new IllegalArgumentException("rya.displayqueryplan must be true or false");
        return new ServerConfiguration(properties.getProperty("server.host", "127.0.0.1"),
                (int)number(properties,"server.port",8080), properties.getProperty("server.context-path", "/web.rya"),
                properties.getProperty("server.query-path", "/queryrdf"), properties.getProperty("server.form-path", "/sparqlQuery.jsp"),
                properties.getProperty("server.load-path", "/loadrdf"), (int)number(properties,"query.timeout-seconds",120),
                number(properties,"query.memory-bytes",64L<<20), (int)number(properties,"server.max-request-bytes",1L<<20),
                (int)number(properties,"server.max-response-bytes",8L<<20), (int)number(properties,"server.max-concurrent-queries",16),
                Boolean.parseBoolean(display), properties.getProperty("source.namespace", "urn:euphorya:lake:"),
                properties.getProperty("source.file", ""), properties.getProperty("source.id", "file"),
                properties.getProperty("source.relation", "rows"), number(properties,"source.discovery-bytes",16L<<20),
                properties.getProperty("server.graph-path", "/statements"), properties.getProperty("server.update-path", "/update"),
                flag(properties,"store.writes-enabled",true), flag(properties,"inference.enabled",true),
                properties.getProperty("store.path",""), (int)number(properties,"store.max-quads",0),
                io.euphorya.source.InferenceProfile.parse(properties.getProperty("inference.profile","rdfs")),properties.getProperty("source.enrichment-file",""),parseKeyColumns(properties.getProperty("source.key-columns","")),(int)number(properties,"store.cache-mib",64),properties.getProperty("store.backend","mvstore"),flag(properties,"store.compaction.enabled",true),(int)number(properties,"store.compaction.idle-ms",5000),(int)number(properties,"store.compaction.slice-ms",25));
    }
    private static List<String> parseKeyColumns(String value) {
        return value.isBlank()?List.of():Arrays.stream(value.split(",",-1)).map(String::trim).toList();
    }
    private static boolean flag(Properties p,String key,boolean fallback) {
        String value=p.getProperty(key,Boolean.toString(fallback));
        if(!value.equalsIgnoreCase("true")&&!value.equalsIgnoreCase("false"))throw new IllegalArgumentException("Invalid boolean setting: "+key);
        return Boolean.parseBoolean(value);
    }
    private static long number(Properties p, String key, long fallback) {
        try {
            long value = Long.parseLong(p.getProperty(key, Long.toString(fallback)));
            if (value < 0 || (!key.endsWith("bytes") && value > Integer.MAX_VALUE)) throw new NumberFormatException();
            if ((key.equals("server.max-request-bytes") || key.equals("server.max-response-bytes")) && value > Integer.MAX_VALUE)
                throw new NumberFormatException();
            return value;
        } catch (NumberFormatException failure) { throw new IllegalArgumentException("Invalid numeric setting: " + key); }
    }
    /** Defaults < classpath environment.properties < file < environment < JVM properties < CLI overrides. */
    public static ServerConfiguration load(Path file, Map<String,String> environment, Properties system,
                                           Properties overrides, ClassLoader loader) throws IOException {
        var p = new Properties();
        try (var stream = loader.getResourceAsStream("environment.properties")) {
            if (stream != null) p.load(new InputStreamReader(stream, StandardCharsets.UTF_8));
        }
        if (file != null) try (var reader = Files.newBufferedReader(file)) { p.load(reader); }
        for (String key : KEYS) {
            String envKey = "EUPHORYA_" + key.toUpperCase(Locale.ROOT).replace('.', '_').replace('-', '_');
            if (environment.containsKey(envKey)) p.setProperty(key, environment.get(envKey));
            if (system.containsKey(key)) p.setProperty(key, system.getProperty(key));
        }
        p.putAll(overrides); return from(p);
    }
}
