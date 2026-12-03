package io.euphorya.server;

import com.sun.net.httpserver.*;
import io.euphorya.algebra.QueryRequest;
import io.euphorya.engine.*;
import io.euphorya.planner.Explain;
import io.euphorya.source.QueryBudget;
import io.euphorya.server.internal.http.SparqlResults;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Embeddable web.rya read profile. Open/use/close source sessions on the same request thread. */
public final class RyaHttpServer implements AutoCloseable {
    public interface Session extends AutoCloseable {
        EuphoryaEngine engine();
        @Override void close();
    }
    @FunctionalInterface public interface Sessions { Session open(QueryBudget budget); }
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
        boolean admitted = false;
        var cancelled = new AtomicBoolean(); ScheduledFuture<?> deadline = null;
        try {
            if (!permits.tryAcquire()) throw new HttpFailure(503, "Query capacity exhausted");
            admitted = true;
            deadline = deadlines.schedule(() -> { cancelled.set(true); exchange.close(); }, config.timeoutSeconds(), TimeUnit.SECONDS);
            var budget = new QueryBudget(config.memoryBytes(), 0, Instant.now().plusSeconds(config.timeoutSeconds()), cancelled::get);
            String path = exchange.getRequestURI().getRawPath();
            if (path.equals(config.formEndpoint())) {
                method(exchange, "GET");
                String form = "<!doctype html><html><head><meta charset=\"utf-8\"><title>Euphorya SPARQL</title></head>"
                        + "<body><h1>SPARQL query</h1><form method=\"get\" action=\"" + config.queryEndpoint()
                        + "\"><textarea name=\"query\" rows=\"12\" cols=\"80\">SELECT ?s ?p ?o WHERE { ?s ?p ?o } LIMIT 100</textarea>"
                        + "<select name=\"query.resultformat\"><option>xml</option><option>json</option></select><button>Run query</button></form>"
                        + "<p>Read-only SELECT profile. RDF loading, updates, inference and visibility controls are not implemented.</p></body></html>";
                send(exchange, 200, "text/html", form.getBytes(StandardCharsets.UTF_8)); return;
            }
            if (path.equals(config.loadEndpoint())) {
                method(exchange, "POST"); throw new HttpFailure(501, "RDF loading is not implemented; configure a read source");
            }
            if (!path.equals(config.queryEndpoint())) throw new HttpFailure(404, "Unknown endpoint");
            method(exchange, "GET", "POST");
            var parameters = parameters(exchange);
            for (var key : parameters.keySet()) {
                if (!Set.of("query", "query.resultformat", "query.infer", "query.auth", "conf.cv", "nullout", "callback", "padding").contains(key))
                    throw new HttpFailure(400, "Unsupported query parameter");
                if (Set.of("query.auth", "conf.cv", "callback", "padding").contains(key) && !parameters.get(key).isEmpty())
                    throw new HttpFailure(501, "Authorization, visibility and JSONP parameters are not implemented");
                if ((key.equals("query.infer") || key.equals("nullout")) && !parameters.get(key).equalsIgnoreCase("false"))
                    throw new HttpFailure(501, "Inference and nullout modes are not implemented");
            }
            String query = parameters.get("query");
            if (query == null || query.isBlank()) throw new HttpFailure(400, "A nonempty query parameter is required");
            String requested = parameters.get("query.resultformat");
            Format format;
            if (requested == null) format = negotiated(exchange.getRequestHeaders().getFirst("Accept"));
            else if (requested.equalsIgnoreCase("json")) format = new Format(true, "application/json");
            else if (requested.equalsIgnoreCase("xml")) format = new Format(false, "text/xml");
            else throw new HttpFailure(406, "Use XML or JSON query results");
            byte[] body;
            try (var session = sessions.open(budget)) {
                var prepared = session.engine().prepare(QueryRequest.sparql(query, config.baseIri()), budget);
                if (config.displayQueryPlan()) System.getLogger(RyaHttpServer.class.getName()).log(System.Logger.Level.INFO, Explain.text(prepared.plan().root()));
                body = SparqlResults.write(prepared, budget, format.json(), config.maxResponseBytes());
            }
            budget.check();
            send(exchange, 200, format.media(), body);
        } catch (HttpFailure failure) { error(exchange, failure.status, failure.getMessage()); }
        catch (PreparationOverloadedException failure) { error(exchange, 503, "Query preparation capacity exhausted"); }
        catch (SparqlResults.LimitExceeded failure) { error(exchange, 507, "Result exceeds configured response limit; add LIMIT"); }
        catch (UnsupportedOperationException failure) { error(exchange, 501, "Query requires an unsupported feature"); }
        catch (IllegalArgumentException failure) { error(exchange, 400, "Invalid query or request"); }
        catch (RuntimeException failure) { error(exchange, cancelled.get() ? 504 : 500, "Query could not be completed"); }
        finally {
            if (deadline != null) deadline.cancel(false);
            if (admitted) permits.release(); exchange.close();
        }
    }
    private record Format(boolean json, String media) {}
    private record Accept(String media, double quality) {}
    private static Format negotiated(String accept) {
        if (accept == null || accept.isBlank()) return new Format(false, "text/xml");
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
        Format selected = null; double best = 0;
        for (String media : List.of("text/xml", "application/sparql-results+xml", "application/xml", "application/json", "application/sparql-results+json")) {
            int specificity = -1; double quality = 0;
            for (var range : ranges) {
                int score = range.media().equals(media) ? 2 : range.media().equals(media.split("/")[0] + "/*") ? 1 : range.media().equals("*/*") ? 0 : -1;
                if (score > specificity) { specificity = score; quality = range.quality(); }
                else if (score >= 0 && score == specificity) quality = Math.max(quality, range.quality());
            }
            if (specificity >= 0 && quality > best) { best = quality; selected = new Format(media.endsWith("json"), media); }
        }
        if (selected == null) throw new HttpFailure(406, "Use XML or JSON query results");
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
            else if (type.equals("application/sparql-query")) put(result, "query", text);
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
        exchange.sendResponseHeaders(status, body.length); exchange.getResponseBody().write(body);
    }
    @Override public void close() {
        if (closed.compareAndSet(false, true)) { server.stop(0); executor.shutdownNow(); deadlines.shutdownNow(); }
    }
}
