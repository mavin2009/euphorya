package io.euphorya.server;

import io.euphorya.engine.EuphoryaEngine;
import io.euphorya.model.*;
import io.euphorya.rdf.memory.MemoryRdfDataset;
import org.junit.jupiter.api.Test;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import javax.xml.parsers.DocumentBuilderFactory;
import static org.junit.jupiter.api.Assertions.*;

class RyaHttpServerTest {
    private static final String QUERY = "SELECT ?s ?o WHERE {?s <urn:p> ?o}";
    private static final Term.Iri STRING = new Term.Iri("http://www.w3.org/2001/XMLSchema#string");
    private static ServerConfiguration config(String... entries) {
        var p = new Properties(); p.setProperty("server.port", "0");
        for (int i = 0; i < entries.length; i += 2) p.setProperty(entries[i], entries[i+1]);
        return ServerConfiguration.from(p);
    }
    private static final class Fixture implements AutoCloseable {
        final AtomicInteger opened = new AtomicInteger(), closed = new AtomicInteger();
        final RyaHttpServer server; final HttpClient client = HttpClient.newHttpClient();
        Fixture(ServerConfiguration config) throws Exception {
            var data = new MemoryRdfDataset("default", List.of(
                    Quad.triple(new Term.Iri("urn:one"), new Term.Iri("urn:p"), new Term.Literal("Ada & <x> \"é😀\"\n", STRING, Optional.empty())),
                    Quad.triple(new Term.BlankNode("a", "same"), new Term.Iri("urn:p"), new Term.Literal("bonjour", new Term.Iri("http://www.w3.org/1999/02/22-rdf-syntax-ns#langString"), Optional.of("fr"))),
                    Quad.triple(new Term.BlankNode("b", "same"), new Term.Iri("urn:p"), new Term.Iri("urn:value"))));
            server = new RyaHttpServer(config, budget -> {
                opened.incrementAndGet(); Thread owner = Thread.currentThread();
                return new RyaHttpServer.Session() {
                    public EuphoryaEngine engine() { assertSame(owner, Thread.currentThread()); return new EuphoryaEngine(data); }
                    public void close() { assertSame(owner, Thread.currentThread()); closed.incrementAndGet(); }
                };
            }); server.start();
        }
        URI uri(String path) { return URI.create("http://127.0.0.1:" + server.address().getPort() + path); }
        HttpResponse<String> get(String path) throws Exception { return send(HttpRequest.newBuilder(uri(path)).GET()); }
        HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
            return client.send(request.timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.ofString());
        }
        public void close() { server.close(); client.close(); assertEquals(opened.get(), closed.get()); }
    }
    private static String encoded(String query) { return URLEncoder.encode(query, StandardCharsets.UTF_8); }

    @Test void constructGetAndPostNegotiateRdfAndKeepSelectUnchanged() throws Exception {
        try (var f = new Fixture(config())) {
            String query = "CONSTRUCT {?s <urn:copy> ?o} WHERE {?s <urn:p> ?o}";
            for (String media : List.of("text/turtle", "application/rdf+xml", "application/n-triples")) {
                var response = f.send(HttpRequest.newBuilder(f.uri("/web.rya/queryrdf"))
                        .header("Content-Type", "application/sparql-query").header("Accept", media)
                        .POST(HttpRequest.BodyPublishers.ofString(query)));
                assertEquals(200, response.statusCode(), response.body());
                assertTrue(response.headers().firstValue("Content-Type").orElseThrow().startsWith(media));
                var triples = io.euphorya.rdf.io.RdfDocuments.parse(response.body().getBytes(StandardCharsets.UTF_8),
                        media, "urn:base:", 1L << 20, 100, () -> {});
                assertEquals(3, triples.size());
                assertTrue(triples.stream().allMatch(q -> q.predicate().equals(new Term.Iri("urn:copy"))));
            }
            var get = f.get("/web.rya/queryrdf?query=" + encoded(query) + "&query.resultformat=xml");
            assertEquals(200, get.statusCode()); assertTrue(get.body().contains("rdf:RDF"));
            assertEquals(200, f.get("/web.rya/queryrdf?query=" + encoded(QUERY)).statusCode());
            assertEquals(406, f.get("/web.rya/queryrdf?query=" + encoded(query) + "&query.resultformat=json").statusCode());
            var incompatible = f.send(HttpRequest.newBuilder(f.uri("/web.rya/queryrdf?query=" + encoded(query)))
                    .header("Accept", "application/sparql-results+json").GET());
            assertEquals(406, incompatible.statusCode());
            assertEquals(200, f.get("/web.rya/queryrdf?query=" + encoded("CONSTRUCT {} WHERE {?s ?p ?o}")).statusCode());
        }
    }
    @Test void constructResponseLimitFailsBeforeReturningPartialGraph() throws Exception {
        try (var f = new Fixture(config("server.max-response-bytes", "64"))) {
            var response = f.get("/web.rya/queryrdf?query=" + encoded("CONSTRUCT WHERE {?s ?p ?o}"));
            assertEquals(507, response.statusCode(), response.body());
        }
    }
    @Test void legacyGetReturnsValidXmlWithScopedBlankNodesAndLanguageTags() throws Exception {
        try (var f = new Fixture(config())) {
            var response = f.get("/web.rya/queryrdf?query=" + encoded(QUERY)); assertEquals(200, response.statusCode());
            assertTrue(response.headers().firstValue("Content-Type").orElseThrow().startsWith("text/xml"));
            var factory = DocumentBuilderFactory.newInstance(); factory.setNamespaceAware(true);
            var xml = factory.newDocumentBuilder().parse(new java.io.ByteArrayInputStream(response.body().getBytes(StandardCharsets.UTF_8)));
            assertEquals(3, xml.getElementsByTagNameNS("*", "result").getLength());
            var blanks = xml.getElementsByTagNameNS("*", "bnode"); assertEquals(2, blanks.getLength());
            assertNotEquals(blanks.item(0).getTextContent(), blanks.item(1).getTextContent());
            assertTrue(response.body().contains("xml:lang=\"fr\"")); assertTrue(response.body().contains("&amp;"));
        }
    }
    @Test void formPostAndRawSparqlPostReturnJsonAndNegotiateMediaType() throws Exception {
        try (var f = new Fixture(config())) {
            var response = f.send(HttpRequest.newBuilder(f.uri("/web.rya/queryrdf"))
                    .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                    .POST(HttpRequest.BodyPublishers.ofString("query=" + encoded(QUERY) + "&query.resultformat=json")));
            assertEquals(200, response.statusCode()); assertTrue(response.body().startsWith("{\"head\":{\"vars\":[\"s\",\"o\"]}"));
            assertTrue(response.body().contains("\\\"é😀\\\"\\u000a")); assertTrue(response.body().contains("\"xml:lang\":\"fr\""));
            var raw = f.send(HttpRequest.newBuilder(f.uri("/web.rya/queryrdf"))
                    .header("Content-Type", "application/sparql-query").header("Accept", "application/sparql-results+json")
                    .POST(HttpRequest.BodyPublishers.ofString(QUERY)));
            assertEquals(200, raw.statusCode()); assertEquals(response.body(), raw.body());
            assertTrue(raw.headers().firstValue("Content-Type").orElseThrow().startsWith("application/sparql-results+json"));
        }
    }
    @Test void emptyResultsKeepProjectedVariableHeader() throws Exception {
        try (var f = new Fixture(config())) {
            var response = f.get("/web.rya/queryrdf?query=" + encoded("SELECT ?missing WHERE {?missing <urn:none> ?o}") + "&query.resultformat=json");
            assertEquals(200, response.statusCode()); assertEquals("{\"head\":{\"vars\":[\"missing\"]},\"results\":{\"bindings\":[]}}", response.body());
        }
    }
    @Test void configuredRoutesAreExactAndFormUsesConfiguredAction() throws Exception {
        try (var f = new Fixture(config("server.context-path", "/graphs", "server.query-path", "/sparql", "server.form-path", "/query", "server.load-path", "/import"))) {
            var form = f.get("/graphs/query"); assertEquals(200, form.statusCode()); assertTrue(form.body().contains("action=\"/graphs/sparql\""));
            assertEquals(200, f.get("/graphs/sparql?query=" + encoded(QUERY)).statusCode());
            assertEquals(404, f.get("/web.rya/queryrdf?query=" + encoded(QUERY)).statusCode());
            assertEquals(404, f.get("/graphs/sparql/extra?query=" + encoded(QUERY)).statusCode());
        }
    }
    @Test void unsupportedOperationsNeverPretendToSucceed() throws Exception {
        try (var f = new Fixture(config())) {
            var load = f.send(HttpRequest.newBuilder(f.uri("/web.rya/loadrdf")).header("Content-Type", "application/n-triples").POST(HttpRequest.BodyPublishers.ofString("<urn:s> <urn:p> <urn:o> .")));
            assertEquals(501, load.statusCode()); assertEquals(1, f.opened.get());
            assertEquals(405, f.get("/web.rya/loadrdf").statusCode());
            assertEquals(405, f.get("/web.rya/queryrdf?query=" + encoded("INSERT DATA {<urn:s> <urn:p> <urn:o>} ")).statusCode());
            for (String suffix : List.of("query.auth=SECRET", "conf.cv=PRIVATE", "query.infer=true", "callback=alert")) {
                var response = f.get("/web.rya/queryrdf?query=" + encoded(QUERY) + "&" + suffix);
                assertEquals(501, response.statusCode()); assertFalse(response.body().contains("SECRET"));
            }
        }
    }
    @Test void malformedDuplicateAndOversizedRequestsAreRejectedBeforeSourceOpening() throws Exception {
        try (var f = new Fixture(config("server.max-request-bytes", "128"))) {
            assertEquals(400, f.get("/web.rya/queryrdf").statusCode());
            assertEquals(400, f.get("/web.rya/queryrdf?query=a&query=b").statusCode());
            assertEquals(400, f.get("/web.rya/queryrdf?query=%FF").statusCode());
            var bad = f.send(HttpRequest.newBuilder(f.uri("/web.rya/queryrdf")).header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString("query=%ZZ")));
            assertEquals(400, bad.statusCode());
            var large = f.send(HttpRequest.newBuilder(f.uri("/web.rya/queryrdf")).header("Content-Type", "application/sparql-query")
                    .POST(HttpRequest.BodyPublishers.ofString("x".repeat(129))));
            assertEquals(413, large.statusCode()); assertEquals(0, f.opened.get());
        }
    }
    @Test void responseLimitFailsBeforeSendingPartialSuccessAndClosesSession() throws Exception {
        try (var f = new Fixture(config("server.max-response-bytes", "32"))) {
            var response = f.get("/web.rya/queryrdf?query=" + encoded(QUERY)); assertEquals(507, response.statusCode());
            assertFalse(response.body().contains("<sparql")); assertEquals(1, f.closed.get());
        }
    }
    @Test void mediaTypesMethodsAndAcceptQualityAreValidated() throws Exception {
        try (var f = new Fixture(config())) {
            var path = "/web.rya/queryrdf?query=" + encoded(QUERY);
            assertEquals(405, f.send(HttpRequest.newBuilder(f.uri(path)).DELETE()).statusCode());
            assertEquals(415, f.send(HttpRequest.newBuilder(f.uri(path)).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("{}"))).statusCode());
            assertEquals(406, f.send(HttpRequest.newBuilder(f.uri(path)).header("Accept", "image/png").GET()).statusCode());
            assertEquals(406, f.send(HttpRequest.newBuilder(f.uri(path)).header("Accept", "*/*;q=0").GET()).statusCode());
            var response = f.send(HttpRequest.newBuilder(f.uri(path)).header("Accept", "text/xml;q=0.1,application/json;q=0.9").GET());
            assertEquals(200, response.statusCode()); assertTrue(response.body().startsWith("{"));
        }
    }
    @Test void malformedQueriesAreRejectedBeforeOpeningSessions() throws Exception {
        try (var f = new Fixture(config())) {
            assertEquals(400, f.get("/web.rya/queryrdf?query=" + encoded("SELECT WHERE {")).statusCode());
            assertEquals(0, f.opened.get()); assertEquals(0, f.closed.get());
        }
    }
    @Test void deadlineAbortsTheExchangeAndClosesTheRequestSession() throws Exception {
        var closed = new CountDownLatch(1);
        try (var server = new RyaHttpServer(config("query.timeout-seconds", "1"), budget -> new RyaHttpServer.Session() {
            public EuphoryaEngine engine() {
                while (true) { budget.check(); java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1)); }
            }
            public void close() { closed.countDown(); }
        }); var client = HttpClient.newHttpClient()) {
            server.start();
            var uri = URI.create("http://127.0.0.1:" + server.address().getPort() + "/web.rya/queryrdf");
            var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).header("Content-Type", "application/sparql-query")
                    .POST(HttpRequest.BodyPublishers.ofString(QUERY)).build();
            // Cancellation may send its explicit 504 just before the deadline task closes the
            // socket. Both outcomes terminate the request; a successful response is never valid.
            try { assertEquals(504,client.send(request,HttpResponse.BodyHandlers.ofString()).statusCode()); }
            catch(java.io.IOException closedExchange) { /* Deadline closed the transport first. */ }
            assertTrue(closed.await(5, TimeUnit.SECONDS));
        }
    }
    @Test void saturationReturns503WithoutOpeningAnotherSource() throws Exception {
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1); var opened = new AtomicInteger();
        try (var server = new RyaHttpServer(config("server.max-concurrent-queries", "1"), budget -> {
            opened.incrementAndGet(); entered.countDown();
            try { if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Test timed out"); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
            return new RyaHttpServer.Session() {
                public EuphoryaEngine engine() { return new EuphoryaEngine(new MemoryRdfDataset("default", List.of())); }
                public void close() {}
            };
        }); var client = HttpClient.newHttpClient()) {
            server.start(); var uri = URI.create("http://127.0.0.1:" + server.address().getPort() + "/web.rya/queryrdf?query=" + encoded(QUERY));
            var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).build();
            var first = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertEquals(503, client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode()); assertEquals(1, opened.get());
            } finally { release.countDown(); }
            assertEquals(200, first.get(5, TimeUnit.SECONDS).statusCode());
        }
    }
}
