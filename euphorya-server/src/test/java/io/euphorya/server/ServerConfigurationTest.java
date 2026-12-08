package io.euphorya.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.net.URLClassLoader;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ServerConfigurationTest {
    @TempDir Path dir;
    @Test void defaultsMatchTheNativeProfile() {
        var config = ServerConfiguration.defaults();
        assertEquals("/web.rya/statements", config.graphEndpoint()); assertEquals("/web.rya/update", config.updateEndpoint());
        assertTrue(config.writesEnabled()); assertTrue(config.inferenceEnabled()); assertEquals(0, config.maxQuads()); assertEquals(64,config.storeCacheMiB());
        assertEquals(8080, config.port()); assertEquals("127.0.0.1", config.host());
        assertEquals("/web.rya/queryrdf", config.queryEndpoint()); assertEquals("/web.rya/loadrdf", config.loadEndpoint());
        assertEquals("/web.rya/sparqlQuery.jsp", config.formEndpoint()); assertEquals(120, config.timeoutSeconds());
    }
    @Test void explicitSourceKeysAreValidatedAndPreserveCompositeOrder() {
        var p=new Properties();p.setProperty("source.file","input.csv");p.setProperty("source.key-columns","document, revision");
        assertEquals(List.of("document","revision"),ServerConfiguration.from(p).sourceKeyColumns());
        for(String value:List.of("document,document","document,",",revision")){
            p.setProperty("source.key-columns",value);assertThrows(IllegalArgumentException.class,()->ServerConfiguration.from(p));
        }
        p.setProperty("source.key-columns","document");p.remove("source.file");
        assertThrows(IllegalArgumentException.class,()->ServerConfiguration.from(p));
    }
    @Test void propertySourcesHaveDeterministicPrecedence() throws Exception {
        Files.writeString(dir.resolve("environment.properties"), "server.port=8001\nserver.host=localhost\n");
        var explicit = dir.resolve("custom.properties"); Files.writeString(explicit, "server.port=8002\nserver.context-path=/graphs\nrya.displayqueryplan=true\n");
        var system = new Properties(); system.setProperty("server.port", "8004");
        var cli = new Properties(); cli.setProperty("server.port", "8005");
        try (var loader = new URLClassLoader(new java.net.URL[]{dir.toUri().toURL()}, null)) {
            assertEquals(8001, ServerConfiguration.load(null, Map.of(), new Properties(), new Properties(), loader).port());
            assertEquals(8002, ServerConfiguration.load(explicit, Map.of(), new Properties(), new Properties(), loader).port());
            assertEquals(8003, ServerConfiguration.load(explicit, Map.of("EUPHORYA_SERVER_PORT", "8003"), new Properties(), new Properties(), loader).port());
            assertEquals(8004, ServerConfiguration.load(explicit, Map.of("EUPHORYA_SERVER_PORT", "8003"), system, new Properties(), loader).port());
            var config = ServerConfiguration.load(explicit, Map.of("EUPHORYA_SERVER_PORT", "8003"), system, cli, loader);
            assertEquals(8005, config.port()); assertTrue(config.displayQueryPlan()); assertEquals("/graphs/queryrdf", config.queryEndpoint());
        }
    }
    @Test void pathsLimitsAndUnknownKeysFailBeforeBinding() {
        for (var entry : Map.of("server.port", "4294967296", "server.max-request-bytes", "4294967296",
                "query.timeout-seconds", "0", "server.context-path", "/../unsafe", "server.query-path", "/a//b",
                "server.max-concurrent-queries", "0", "rya.displayqueryplan", "maybe", "server.typo", "true").entrySet()) {
            var p = new Properties(); p.setProperty(entry.getKey(), entry.getValue());
            assertThrows(IllegalArgumentException.class, () -> ServerConfiguration.from(p), entry.getKey());
        }
        var p = new Properties(); p.setProperty("server.context-path", "/"); p.setProperty("server.query-path", "/sparql");
        assertEquals("/sparql", ServerConfiguration.from(p).queryEndpoint());
        p.setProperty("server.form-path", "/sparql"); assertThrows(IllegalArgumentException.class, () -> ServerConfiguration.from(p));
    }
    @Test void legacyBackendSecretsAreNeverEchoedOrSilentlyAccepted() {
        for (String key : List.of("instance.password", "mongo.db.userpassword", "rya.tableprefix", "sc.useMongo")) {
            var p = new Properties(); p.setProperty(key, "do-not-print-this");
            var failure = assertThrows(IllegalArgumentException.class, () -> ServerConfiguration.from(p));
            assertTrue(failure.getMessage().contains(key)); assertFalse(failure.getMessage().contains("do-not-print-this"));
        }
    }
    @Test void nativeSettingsValidateBeforeOpeningStorage() {
        for(var entry:Map.of("store.max-quads","-1","store.writes-enabled","maybe","inference.enabled","maybe","server.graph-path","/queryrdf").entrySet()) {
            var p=new Properties();p.setProperty(entry.getKey(),entry.getValue());
            assertThrows(IllegalArgumentException.class,()->ServerConfiguration.from(p));
        }
        var p=new Properties();p.setProperty("source.file","rows.csv");p.setProperty("store.path","native.mv");
        assertThrows(IllegalArgumentException.class,()->ServerConfiguration.from(p));
    }
}
