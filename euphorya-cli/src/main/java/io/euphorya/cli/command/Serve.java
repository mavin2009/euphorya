package io.euphorya.cli.command;

import io.euphorya.engine.EuphoryaEngine;
import io.euphorya.federation.AutoCatalog;
import io.euphorya.rdf.store.NativeStores;
import io.euphorya.storage.StorageConfig;
import io.euphorya.storage.mvstore.MvStoreProvider;
import io.euphorya.model.RdfChange;
import io.euphorya.server.*;
import io.euphorya.source.*;
import java.net.URI;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CountDownLatch;

/** Local web.rya launch profile; every request owns its thread-confined source session. */
public final class Serve {
    private Serve() {}
    public static void run(String[] args) throws Exception {
        String configured = System.getProperty("euphorya.config", System.getenv("EUPHORYA_CONFIG"));
        Path file = configured == null ? (Files.exists(Path.of("environment.properties")) ? Path.of("environment.properties") : null) : Path.of(configured);
        var overrides = new Properties();
        for (int i = 1; i < args.length; i++) {
            if (args[i].equals("--config") && i + 1 < args.length) { file = Path.of(args[++i]); continue; }
            if (!args[i].startsWith("--") || !args[i].contains("="))
                throw new IllegalArgumentException("Use --config <file> or --key=value");
            var option = args[i].substring(2).split("=", 2);
            if (option[0].equals("config")) { file = Path.of(option[1]); continue; }
            String key = switch (option[0]) {
                case "host" -> "server.host"; case "port" -> "server.port";
                case "context-path" -> "server.context-path"; case "file" -> "source.file";
                default -> option[0];
            };
            if (overrides.putIfAbsent(key, option[1]) != null) throw new IllegalArgumentException("Duplicate setting: " + key);
        }
        var config = ServerConfiguration.load(file, System.getenv(), System.getProperties(), overrides, Serve.class.getClassLoader());
        try (var server = start(config)) {
            var stopped = new CountDownLatch(1);
            var hook = new Thread(() -> { server.close(); stopped.countDown(); }, "euphorya-server-shutdown");
            Runtime.getRuntime().addShutdownHook(hook);
            System.out.println("SPARQL endpoint: " + new URI("http", null, config.host(), server.address().getPort(), config.queryEndpoint(), null, null));
            try { stopped.await(); }
            finally { try { Runtime.getRuntime().removeShutdownHook(hook); } catch (IllegalStateException shutdown) { /* JVM shutdown owns the hook. */ } }
        }
    }
    public static RyaHttpServer start(ServerConfiguration config) throws Exception {
        RyaHttpServer.Sessions factory;
        if (!config.enrichmentFile().isBlank()) {
            factory=EnrichedSessions.open(config);
        } else if (config.sourceFile().isBlank()) {
            var startup = new QueryBudget(config.memoryBytes(),0,Instant.now().plusSeconds(config.timeoutSeconds()),()->false);
            var persistence = config.storePath().isBlank() ? null : io.euphorya.storage.StorageProviders.discover().open(config.storeBackend(),new StorageConfig(Path.of(config.storePath()),config.storeCacheMiB(),new io.euphorya.storage.MaintenancePolicy(config.compactionEnabled(),config.compactionIdleMillis(),config.compactionSliceMillis())));
            var store = NativeStores.open(persistence, config.maxQuads(), startup, config.inferenceProfile());
            factory = new RyaHttpServer.Sessions() {
                public RyaHttpServer.Session open(QueryBudget budget) {
                    return new RyaHttpServer.Session() {
                        private RdfGraphStore.Snapshot pinned;private boolean mode;
                        public EuphoryaEngine engine() { return engine(false); }
                        public EuphoryaEngine engine(boolean infer) { return new EuphoryaEngine(snapshot(infer).dataset()); }
                        public RdfGraphStore.Snapshot snapshot(boolean infer) {
                            if(pinned!=null&&mode!=infer)throw new IllegalStateException("Session already pins another inference mode");
                            if(pinned==null){pinned=store.snapshot(infer,budget);mode=infer;}return pinned;
                        }
                        public RdfGraphStore.MutationResult apply(List<RdfChange> changes) { close();return store.apply(changes,budget); }
                        public void close() { if(pinned!=null){pinned.close();pinned=null;} }
                    };
                }
                public void close() { store.close(); }
            };
        } else {
            var path = Path.of(config.sourceFile()).toAbsolutePath().normalize();
            var discovery = new QueryBudget(config.memoryBytes(), 0, Instant.now().plusSeconds(config.timeoutSeconds()), () -> false);
            var discovered = TableFiles.discover(path, config.discoveryBytes(), discovery);
            var registration = AutoCatalog.builder(config.baseIri(), "default")
                    .add(new SourceSpec(config.sourceId(), discovered.kind(), path.toUri(), Map.of()), config.sourceRelation(), discovered.table(), config.sourceKeyColumns().isEmpty()?discovered.table().primaryKey():config.sourceKeyColumns(), discovered.table().foreignKeys()).build();
            factory = budget -> {
                var session = registration.open(budget);
                try {
                    var engine = new EuphoryaEngine(session.rdf("default", null), session.graph("default"));
                    return new RyaHttpServer.Session() {
                        public EuphoryaEngine engine() { return engine; }
                        public void close() { session.close(); }
                    };
                } catch (RuntimeException failure) { session.close(); throw failure; }
            };
        }
        RyaHttpServer server;
        try { server = new RyaHttpServer(config, factory); }
        catch (Exception failure) { factory.close(); throw failure; }
        try { server.start(); return server; }
        catch (RuntimeException failure) { server.close(); throw failure; }
    }
}
