package io.euphorya.cli.command;

import io.euphorya.server.ServerConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ServeTest {
    @TempDir Path dir;
    @Test void configuredCsvIsQueriedThroughTheLegacyHttpEndpoint() throws Exception {
        var file = dir.resolve("people.csv"); Files.writeString(file, "id,name\n1,Ada\n2,Bob\n");
        var p = new Properties(); p.setProperty("source.file", file.toString()); p.setProperty("server.port", "0");
        var config = ServerConfiguration.from(p);
        try (var server = Serve.start(config); var client = HttpClient.newHttpClient()) {
            var query = "SELECT ?name WHERE {?s <urn:euphorya:lake:file/rows/column/name> ?name}";
            var uri = URI.create("http://127.0.0.1:" + server.address().getPort() + "/web.rya/queryrdf?query="
                    + URLEncoder.encode(query, StandardCharsets.UTF_8) + "&query.resultformat=json");
            for (int i = 0; i < 2; i++) {
                var response = client.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(200, response.statusCode()); assertTrue(response.body().contains("\"value\":\"Ada\""));
                assertTrue(response.body().contains("\"value\":\"Bob\""));
            }
        }
    }
    @Test void noConfiguredFileStartsAnExplicitlyEmptyReadDataset() throws Exception {
        var p = new Properties(); p.setProperty("server.port", "0");
        try (var server = Serve.start(ServerConfiguration.from(p)); var client = HttpClient.newHttpClient()) {
            var uri = URI.create("http://127.0.0.1:" + server.address().getPort() + "/web.rya/queryrdf?query="
                    + URLEncoder.encode("SELECT ?s WHERE {?s ?p ?o}", StandardCharsets.UTF_8) + "&query.resultformat=json");
            var response = client.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode()); assertTrue(response.body().contains("\"bindings\":[]"));
        }
    }
}
