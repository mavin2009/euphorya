package io.euphorya.server;

import com.sun.net.httpserver.*;
import io.euphorya.algebra.QueryRequest;
import io.euphorya.engine.*;
import io.euphorya.planner.Explain;
import io.euphorya.source.QueryBudget;
import io.euphorya.source.RdfGraphStore;
import io.euphorya.model.*;
import io.euphorya.rdf.io.RdfDocuments;
import io.euphorya.sparql.SparqlUpdates;
import io.euphorya.server.internal.http.SparqlResults;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Embeddable web.rya endpoint profile. Open/use/close source sessions on the same request thread. */
public final class RyaHttpServer implements AutoCloseable {
    public interface Session extends AutoCloseable {
        EuphoryaEngine engine();
        default EuphoryaEngine engine(boolean inference) {
            if (inference) throw new UnsupportedOperationException("Inference unavailable for this source");
            return engine();
        }
        default RdfGraphStore.Snapshot snapshot(boolean inference) { throw new UnsupportedOperationException("Graph access unavailable"); }
        default RdfGraphStore.MutationResult apply(List<RdfChange> changes) { throw new UnsupportedOperationException("Read-only source"); }
        default RdfGraphStore.MutationResult apply(List<RdfChange> changes, String requestId) { return apply(changes); }
        default Map<String,String> responseHeaders() { return Map.of(); }
        @Override void close();
    }
    @FunctionalInterface public interface Sessions extends AutoCloseable {
        Session open(QueryBudget budget);
        /** Control routes also enforce authentication; called before query admission. */
        default boolean control(HttpExchange exchange) throws IOException { return false; }
        default boolean tryAdmit() { return true; }
        default void releaseAdmission() {}
        default void observe(String method, String path, int status, long elapsedNanos) {}
        @Override default void close() {}
    }
    private final ServerConfiguration config;
    private final Sessions sessions;
    private final HttpServer server;
    private final ThreadPoolExecutor executor;
    private final ScheduledExecutorService deadlines = Executors.newSingleThreadScheduledExecutor();
    private final Semaphore permits;
    private final AtomicBoolean closed = new AtomicBoolean();

    public RyaHttpServer(ServerConfiguration config, Sessions sessions) throws IOException {
        this.config = Objects.requireNonNull(config); this.sessions = Objects.requireNonNull(sessions);
        permits = new Semaphore(config.maxConcurrentQueries());
        server = HttpServer.create(new InetSocketAddress(config.host(), config.port()), config.maxConcurrentQueries());
        int workers = config.maxConcurrentQueries() + 1;
        executor = new ThreadPoolExecutor(workers, workers, 0, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(config.maxConcurrentQueries()), new ThreadPoolExecutor.AbortPolicy());
        server.setExecutor(executor); server.createContext("/", this::handle);
    }
    public void start() { if (closed.get()) throw new IllegalStateException("Server closed"); server.start(); }
    public InetSocketAddress address() { return server.getAddress(); }
    private static final class HttpFailure extends RuntimeException {
        final int status;
        HttpFailure(int status, String message) { super(message); this.status = status; }
    }
    private void handle(HttpExchange exchange) throws IOException {
        long started = System.nanoTime();
        String suppliedId=exchange.getRequestHeaders().getFirst("X-Request-Id");
        String requestId=suppliedId!=null&&suppliedId.matches("[A-Za-z0-9_-]{1,96}")?suppliedId:UUID.randomUUID().toString();
        exchange.getResponseHeaders().set("X-Request-Id",requestId);
        boolean admitted = false, sourceAdmitted = false;
        var cancelled = new AtomicBoolean(); ScheduledFuture<?> deadline = null;
        try {
            deadline = deadlines.schedule(() -> { cancelled.set(true); exchange.close(); }, config.timeoutSeconds(), TimeUnit.SECONDS);
            if (sessions.control(exchange)) return;
            if (!permits.tryAcquire()) throw new HttpFailure(503, "Query capacity exhausted");
            admitted = true;
            if (!sessions.tryAdmit()) throw new HttpFailure(503, "Query memory admission exhausted");
            sourceAdmitted = true;
            var budget = new QueryBudget(config.memoryBytes(), 0, Instant.now().plusSeconds(config.timeoutSeconds()), cancelled::get);
            String path = exchange.getRequestURI().getRawPath();
            if (path.equals(config.formEndpoint())) {
                method(exchange, "GET");
                String form = "<!doctype html><html><head><meta charset=\"utf-8\"><title>Euphorya SPARQL</title></head>"
                        + "<body><h1>SPARQL query</h1><form method=\"get\" action=\"" + config.queryEndpoint()
                        + "\"><textarea name=\"query\" rows=\"12\" cols=\"80\">SELECT ?s ?p ?o WHERE { ?s ?p ?o } LIMIT 100</textarea>"
                        + "<select name=\"query.resultformat\"><option>xml</option><option>json</option></select><button>Run query</button></form>"
                        + "<p>SELECT and ASK queries; native stores also support RDF loading, data updates and optional RDFS inference.</p></body></html>";
                send(exchange, 200, "text/html", form.getBytes(StandardCharsets.UTF_8)); return;
            }
            if (path.equals(config.loadEndpoint())) {
                load(exchange, budget); return;
            }
            if (path.equals(config.graphEndpoint())) { graph(exchange, budget); return; }
            if (path.equals(config.updateEndpoint())) { update(exchange, budget); return; }
            if (!path.equals(config.queryEndpoint())) throw new HttpFailure(404, "Unknown endpoint");
            method(exchange, "GET", "POST");
            var parameters = parameters(exchange);
            for (var key : parameters.keySet()) {
                if (!Set.of("query", "query.resultformat", "query.infer", "query.auth", "conf.cv", "nullout", "callback", "padding").contains(key))
                    throw new HttpFailure(400, "Unsupported query parameter");
                if (Set.of("query.auth", "conf.cv", "callback", "padding").contains(key) && !parameters.get(key).isEmpty())
                    throw new HttpFailure(501, "Authorization, visibility and JSONP parameters are not implemented");
                if (key.equals("nullout") && !parameters.get(key).equalsIgnoreCase("false"))
                    throw new HttpFailure(501, "Nullout is not implemented");
            }
            String query = parameters.get("query");
            if (query == null || query.isBlank()) throw new HttpFailure(400, "A nonempty query parameter is required");
            boolean infer = inference(parameters);
            if (SparqlUpdates.isUpdate(query, config.baseIri())) {
                method(exchange, "POST");
                if (infer) throw new HttpFailure(400, "Inference cannot be requested for a mutation");
                applyUpdate(exchange, query, budget); return;
            }
            String requested = parameters.get("query.resultformat");
            boolean construct = io.euphorya.sparql.SparqlFrontend.isConstruct(query, config.baseIri());
            Format format;
            if (construct) {
                String media;
                if (requested == null) media = negotiatedMedia(exchange.getRequestHeaders().getFirst("Accept"),
                        List.of("application/n-triples", "text/turtle", "application/rdf+xml", "application/n-quads", "application/trig"));
                else {
                    try { media = RdfDocuments.mediaType(requested.equalsIgnoreCase("xml") ? "rdfxml" : requested); }
                    catch (UnsupportedOperationException failure) { throw new HttpFailure(406, "CONSTRUCT requires an RDF graph response format"); }
                }
                format = new Format(false, media);
            } else if (requested == null) format = negotiated(exchange.getRequestHeaders().getFirst("Accept"));
            else if (requested.equalsIgnoreCase("json")) format = new Format(true, "application/json");
            else if (requested.equalsIgnoreCase("xml")) format = new Format(false, "text/xml");
            else throw new HttpFailure(406, "Use XML or JSON query results");
            byte[] body;
            try (var session = sessions.open(budget)) {
                var engine=session.engine(infer);
                if (construct) {
                    var prepared = engine.prepareConstruct(QueryRequest.sparql(query, config.baseIri()), budget);
                    if (config.displayQueryPlan()) System.getLogger(RyaHttpServer.class.getName()).log(System.Logger.Level.INFO,
                            "CONSTRUCT over " + Explain.text(prepared.solutions().plan().root()));
                    try (var triples = prepared.execute(budget)) {
                        body = RdfDocuments.write(triples, format.media(), config.maxResponseBytes(), budget::check);
                    }
                } else if(io.euphorya.sparql.SparqlFrontend.isAsk(query,config.baseIri())) {
                    body=SparqlResults.writeBoolean(engine.ask(QueryRequest.sparql(query,config.baseIri()),budget),
                            budget,format.json(),config.maxResponseBytes());
                } else {
                var prepared = engine.prepare(QueryRequest.sparql(query, config.baseIri()), budget);
                if (config.displayQueryPlan()) System.getLogger(RyaHttpServer.class.getName()).log(System.Logger.Level.INFO, Explain.text(prepared.plan().root()));
                body = SparqlResults.write(prepared, budget, format.json(), config.maxResponseBytes());
                }
                session.responseHeaders().forEach((key,value) -> exchange.getResponseHeaders().set(key,value));
            }
            budget.check();
            send(exchange, 200, format.media(), body);
        } catch (HttpFailure failure) { error(exchange, failure.status, failure.getMessage()); }
        catch (ServiceFailure failure) { error(exchange, failure.status(), failure.getMessage()); }
        catch (RdfGraphStore.InconsistentOntology failure) { error(exchange, 422, "Ontology is inconsistent under the configured inference profile"); }
        catch (RdfGraphStore.GraphAlreadyExists failure) { error(exchange, 409, "Graph already exists"); }
        catch (RdfGraphStore.MissingGraph failure) { error(exchange, 404, "Graph does not exist"); }
        catch (RdfGraphStore.LimitExceeded failure) { error(exchange, 507, "Native store exceeds configured resource limit"); }
        catch (RdfDocuments.LimitExceeded failure) { error(exchange, 507, "RDF operation exceeds configured resource limit"); }
        catch (PreparationOverloadedException failure) { error(exchange, 503, "Query preparation capacity exhausted"); }
        catch (SparqlResults.LimitExceeded failure) { error(exchange, 507, "Result exceeds configured response limit; add LIMIT"); }
        catch (UnsupportedOperationException failure) { error(exchange, 501, "Query requires an unsupported feature"); }
        catch (IllegalArgumentException failure) { error(exchange, 400, "Invalid query or request"); }
        catch (RuntimeException failure) {
            var diagnostic=new StringBuilder("request_failed id=").append(requestId);
            Throwable cause=failure;
            for(int depth=0;cause!=null&&depth<5;depth++,cause=cause.getCause()){
                diagnostic.append(" type=").append(cause.getClass().getName()).append(" frames=")
                    .append(Arrays.toString(Arrays.copyOf(cause.getStackTrace(),Math.min(8,cause.getStackTrace().length))));
            }
            System.getLogger(RyaHttpServer.class.getName()).log(System.Logger.Level.ERROR,diagnostic.toString());
            error(exchange, cancelled.get() ? 504 : 500, "Query could not be completed");
        }
        finally {
            try { sessions.observe(exchange.getRequestMethod(), exchange.getRequestURI().getPath(), exchange.getResponseCode(), System.nanoTime()-started); }
            finally {
                if (deadline != null) deadline.cancel(false);
                if (sourceAdmitted) sessions.releaseAdmission();
                if (admitted) permits.release(); exchange.close();
            }
        }
    }
    private RdfGraphStore.MutationResult mutate(HttpExchange exchange, QueryBudget budget, List<RdfChange> changes) {
        var ids = exchange.getRequestHeaders().get("Idempotency-Key");
        if (ids != null && ids.size() != 1) throw new HttpFailure(400, "One Idempotency-Key required");
        String id = ids == null ? UUID.randomUUID().toString() : ids.getFirst();
        if (!id.matches("[A-Za-z0-9_-]{1,96}")) throw new HttpFailure(400, "Invalid Idempotency-Key");
        exchange.getResponseHeaders().set("Idempotency-Key", id);
        try (var session = sessions.open(budget)) {
            var result = session.apply(changes, id);
            session.responseHeaders().forEach((key,value) -> exchange.getResponseHeaders().set(key,value));
            return result;
        }
    }
    private void writable() {
        if (!config.writesEnabled()) throw new HttpFailure(403, "Writes are disabled");
    }
    private boolean inference(Map<String,String> parameters) {
        String value = parameters.getOrDefault("query.infer", "false");
        if (!value.equalsIgnoreCase("true") && !value.equalsIgnoreCase("false")) throw new HttpFailure(400, "query.infer must be true or false");
        boolean infer = Boolean.parseBoolean(value);
        if (infer && !config.inferenceEnabled()) throw new HttpFailure(501, "Inference is disabled");
        return infer;
    }
    private Map<String,String> uriParameters(HttpExchange exchange) {
        String raw = exchange.getRequestURI().getRawQuery();
        if (raw != null && raw.getBytes(StandardCharsets.UTF_8).length > config.maxRequestBytes()) throw new HttpFailure(413, "Request exceeds configured limit");
        var result = new HashMap<String,String>(); decode(raw, result); return result;
    }
    private static void keys(Map<String,String> parameters, String... allowed) {
        for (String key : parameters.keySet()) if (!List.of(allowed).contains(key)) throw new HttpFailure(400, "Unsupported request parameter");
    }
    private byte[] rdfBody(HttpExchange exchange) throws IOException {
        String query = exchange.getRequestURI().getRawQuery();
        int available = config.maxRequestBytes() - (query == null ? 0 : query.getBytes(StandardCharsets.UTF_8).length);
        byte[] bytes = exchange.getRequestBody().readNBytes(available + 1);
        if (bytes.length > available) throw new HttpFailure(413, "Request exceeds configured limit");
        return bytes;
    }
    private List<Quad> document(HttpExchange exchange, Map<String,String> parameters, QueryBudget budget) throws IOException {
        String format = parameters.getOrDefault("format", Optional.ofNullable(exchange.getRequestHeaders().getFirst("Content-Type")).orElse("rdfxml").split(";",2)[0]);
        try { RdfDocuments.mediaType(format); }
        catch (UnsupportedOperationException unsupported) { throw new HttpFailure(415, "Unsupported RDF media type"); }
        return RdfDocuments.parse(rdfBody(exchange), format, config.baseIri(), budget.memoryBytes(), config.maxQuads()==0?Integer.MAX_VALUE:config.maxQuads(), budget::check);
    }
    private void load(HttpExchange exchange, QueryBudget budget) throws IOException {
        method(exchange, "POST"); writable();
        var parameters = uriParameters(exchange); keys(parameters, "format", "graph", "conf.cv");
        if (!parameters.getOrDefault("conf.cv", "").isEmpty()) throw new HttpFailure(501, "Visibility controls are unavailable");
        var quads = document(exchange, parameters, budget);
        var change = parameters.containsKey("graph") ? new RdfChange(RdfChange.Kind.MERGE_GRAPH,
                Optional.of(new Term.Iri(parameters.get("graph"))), quads) : RdfChange.add(quads);
        mutate(exchange, budget, List.of(change));
        send(exchange, 204, "text/plain", new byte[0]);
    }
    private void update(HttpExchange exchange, QueryBudget budget) throws IOException {
        method(exchange, "POST"); writable();
        var parameters = parameters(exchange); keys(parameters, "query", "update");
        if (parameters.containsKey("query") && parameters.containsKey("update")) throw new HttpFailure(400, "Only one update payload is allowed");
        String text = parameters.getOrDefault("update", parameters.get("query"));
        if (text == null || text.isBlank()) throw new HttpFailure(400, "An update is required");
        applyUpdate(exchange, text, budget);
    }
    private void applyUpdate(HttpExchange exchange, String text, QueryBudget budget) throws IOException {
        writable();
        var changes = SparqlUpdates.parse(text, config.baseIri(), budget.memoryBytes(), config.maxQuads()==0?Integer.MAX_VALUE:config.maxQuads(), budget::check);
        mutate(exchange, budget, changes);
        send(exchange, 204, "text/plain", new byte[0]);
    }
    private void graph(HttpExchange exchange, QueryBudget budget) throws IOException {
        method(exchange, "GET", "HEAD", "POST", "PUT", "DELETE");
        var parameters = uriParameters(exchange); keys(parameters, "default", "graph", "format", "query.infer");
        if (parameters.containsKey("default") == parameters.containsKey("graph") || !parameters.getOrDefault("default", "").isEmpty())
            throw new HttpFailure(400, "Select exactly one default or named graph");
        Optional<Term.Iri> target = parameters.containsKey("graph") ? Optional.of(new Term.Iri(parameters.get("graph"))) : Optional.empty();
        boolean infer = inference(parameters);
        String verb = exchange.getRequestMethod();
        if (verb.equals("GET") || verb.equals("HEAD")) {
            String media;
            if (parameters.containsKey("format")) {
                try { media = RdfDocuments.mediaType(parameters.get("format")); }
                catch (UnsupportedOperationException unsupported) { throw new HttpFailure(406, "Unsupported graph response format"); }
            } else media = negotiatedMedia(exchange.getRequestHeaders().getFirst("Accept"),
                    List.of("application/n-triples", "text/turtle", "application/rdf+xml", "application/n-quads", "application/trig"));
            byte[] body;
            try (var session = sessions.open(budget)) {
                var snapshot = session.snapshot(infer);
                if (!snapshot.graphs().contains(target)) throw new RdfGraphStore.MissingGraph();
                var triples = new ArrayList<Quad>();
                for (var quad : snapshot.graphQuads(target,budget)) { budget.check();
                    triples.add(new Quad(Optional.empty(), quad.subject(), quad.predicate(), quad.object())); }
                body = RdfDocuments.write(triples, media, config.maxResponseBytes(), budget::check);
            }
            send(exchange, 200, media, body); return;
        }
        writable();
        if (infer) throw new HttpFailure(400, "Inference cannot be requested for a mutation");
        var kind = switch (verb) { case "POST" -> RdfChange.Kind.MERGE_GRAPH; case "PUT" -> RdfChange.Kind.REPLACE_GRAPH; default -> RdfChange.Kind.DROP_GRAPH; };
        var quads = verb.equals("DELETE") ? List.<Quad>of() : document(exchange, parameters, budget);
        RdfGraphStore.MutationResult result;
        result = mutate(exchange, budget, List.of(new RdfChange(kind, target, quads)));
        send(exchange, !verb.equals("DELETE") && !result.graphExisted() ? 201 : 204, "text/plain", new byte[0]);
    }
    private record Format(boolean json, String media) {}
    private record Accept(String media, double quality) {}
    private static Format negotiated(String accept) {
        String media = negotiatedMedia(accept, List.of("text/xml", "application/sparql-results+xml", "application/xml", "application/json", "application/sparql-results+json"));
        return new Format(media.endsWith("json"), media);
    }
    private static String negotiatedMedia(String accept, List<String> supported) {
        if (accept == null || accept.isBlank()) return supported.getFirst();
        var ranges = new ArrayList<Accept>();
        for (String part : accept.split(",")) {
            var pieces = part.trim().toLowerCase(Locale.ROOT).split(";"); double quality = 1;
            for (int i = 1; i < pieces.length; i++) if (pieces[i].trim().startsWith("q=")) {
                try { quality = Double.parseDouble(pieces[i].trim().substring(2)); }
                catch (NumberFormatException failure) { throw new HttpFailure(400, "Invalid Accept header"); }
            }
            if (!Double.isFinite(quality) || quality < 0 || quality > 1) throw new HttpFailure(400, "Invalid Accept header");
            ranges.add(new Accept(pieces[0], quality));
        }
        String selected = null; double best = 0;
        for (String media : supported) {
            int specificity = -1; double quality = 0;
            for (var range : ranges) {
                int score = range.media().equals(media) ? 2 : range.media().equals(media.split("/")[0] + "/*") ? 1 : range.media().equals("*/*") ? 0 : -1;
                if (score > specificity) { specificity = score; quality = range.quality(); }
                else if (score >= 0 && score == specificity) quality = Math.max(quality, range.quality());
            }
            if (specificity >= 0 && quality > best) { best = quality; selected = media; }
        }
        if (selected == null) throw new HttpFailure(406, "No acceptable response media type");
        return selected;
    }
    private Map<String,String> parameters(HttpExchange exchange) throws IOException {
        var result = new HashMap<String,String>();
        String raw = exchange.getRequestURI().getRawQuery();
        int used = raw == null ? 0 : raw.getBytes(StandardCharsets.UTF_8).length;
        if (used > config.maxRequestBytes()) throw new HttpFailure(413, "Request exceeds configured limit");
        decode(raw, result);
        if (exchange.getRequestMethod().equals("POST")) {
            byte[] body = exchange.getRequestBody().readNBytes(config.maxRequestBytes() - used + 1);
            if (body.length > config.maxRequestBytes() - used) throw new HttpFailure(413, "Request exceeds configured limit");
            String type = Optional.ofNullable(exchange.getRequestHeaders().getFirst("Content-Type")).orElse("").split(";",2)[0].trim().toLowerCase(Locale.ROOT);
            String text = utf8(body);
            if (type.equals("application/x-www-form-urlencoded")) decode(text, result);
            else if (type.equals("application/sparql-query") || type.equals("application/sparql-update")) put(result, "query", text);
            else throw new HttpFailure(415, "Use application/x-www-form-urlencoded or application/sparql-query");
        }
        return result;
    }
    private static void decode(String encoded, Map<String,String> result) {
        if (encoded == null || encoded.isEmpty()) return;
        for (String pair : encoded.split("&", -1)) {
            var parts = pair.split("=", 2);
            put(result, component(parts[0]), component(parts.length == 2 ? parts[1] : ""));
        }
    }
    private static String utf8(byte[] bytes) {
        try { return StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString(); }
        catch (java.nio.charset.CharacterCodingException failure) { throw new HttpFailure(400, "Invalid UTF-8 request"); }
    }
    private static String component(String encoded) {
        var bytes = new ByteArrayOutputStream();
        for (int i = 0; i < encoded.length(); i++) {
            char c = encoded.charAt(i);
            if (c == '%') {
                if (i + 2 >= encoded.length()) throw new HttpFailure(400, "Invalid form encoding");
                int high = Character.digit(encoded.charAt(++i), 16), low = Character.digit(encoded.charAt(++i), 16);
                if (high < 0 || low < 0) throw new HttpFailure(400, "Invalid form encoding");
                bytes.write((high << 4) | low);
            } else if (c == '+') bytes.write(' ');
            else {
                int point = encoded.codePointAt(i); i += Character.charCount(point) - 1;
                bytes.writeBytes(new String(Character.toChars(point)).getBytes(StandardCharsets.UTF_8));
            }
        }
        return utf8(bytes.toByteArray());
    }
    private static void put(Map<String,String> target, String key, String value) {
        if (target.putIfAbsent(key, value) != null) throw new HttpFailure(400, "Duplicate request parameter");
    }
    private static void method(HttpExchange exchange, String... allowed) {
        if (!List.of(allowed).contains(exchange.getRequestMethod())) {
            exchange.getResponseHeaders().set("Allow", String.join(", ", allowed)); throw new HttpFailure(405, "Method not allowed");
        }
    }
    private static void error(HttpExchange exchange, int status, String message) throws IOException {
        send(exchange, status, "text/plain", (message + "\n").getBytes(StandardCharsets.UTF_8));
    }
    private static void send(HttpExchange exchange, int status, String type, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", type + "; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        if (status == 204 || exchange.getRequestMethod().equals("HEAD")) exchange.sendResponseHeaders(status, -1);
        else { exchange.sendResponseHeaders(status, body.length); exchange.getResponseBody().write(body); }
    }
    @Override public void close() {
        if (closed.compareAndSet(false, true)) { server.stop(0); executor.shutdownNow(); deadlines.shutdownNow(); sessions.close(); }
    }
}
