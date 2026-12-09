package io.euphorya.cli.command;
import io.euphorya.cli.*;

import io.euphorya.algebra.QueryRequest;
import io.euphorya.engine.EuphoryaEngine;
import io.euphorya.federation.AutoCatalog;
import io.euphorya.source.*;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.List;

/** Query a discovered local file through automatic mappings and bounded source access. */
public final class FileQuery {
    private FileQuery() {}
    public static void run(String file, String language, String text) {run(file,language,text,List.of());}
    public static void run(String file, String language, String text,List<String> keys) {
        String namespace = "urn:euphorya:lake:";
        var request = switch (language) {
            case "sparql" -> QueryRequest.sparql(text, namespace);
            case "cypher", "cypher-graph" -> QueryRequest.cypher(text, "default");
            default -> throw new IllegalArgumentException("Language must be sparql, cypher or cypher-graph");
        };
        var path = Path.of(file).toAbsolutePath().normalize();
        var budget = new QueryBudget(64L << 20, 0, Instant.now().plusSeconds(60), () -> false);
        var discovered=TableFiles.discover(path,16L<<20,budget);var table=discovered.table();
        var spec = new SourceSpec("file", discovered.kind(), path.toUri(), Map.of());
        var registration = AutoCatalog.builder(namespace, "default").add(spec, "rows", table, keys.isEmpty()?table.primaryKey():keys, table.foreignKeys()).build();
        try (var session = registration.open(budget)) {
            var engine = new EuphoryaEngine(session.rdf("default", null), session.graph("default"));
            System.err.println("source_schema="+table.schema()+" discovery_rows="+table.discoveryRows()+" discovery_bytes="+table.discoveryBytes());
            if(language.equals("sparql")&&io.euphorya.sparql.SparqlFrontend.isAsk(text,namespace)) {
                System.out.println(engine.ask(request,budget));return;
            }
            if (language.equals("sparql") && io.euphorya.sparql.SparqlFrontend.isConstruct(text, namespace)) {
                try (var triples = engine.construct(request, budget)) {
                    byte[] rdf = io.euphorya.rdf.io.RdfDocuments.write(triples, "ntriples", 8 << 20, budget::check);
                    System.out.print(new String(rdf, java.nio.charset.StandardCharsets.UTF_8));
                    System.err.println("query_metrics=" + triples.metrics().counters());
                }
                return;
            }
            if (language.equals("cypher-graph")) {
                var graph = engine.queryGraph(request, budget);
                graph.nodes().forEach(System.out::println); graph.edges().forEach(System.out::println);
                System.err.println("query_metrics=" + graph.metrics().counters()); return;
            }
            try (var result = engine.query(request, budget)) {
                result.forEachRemaining(System.out::println);
                System.err.println("source_access="+session.access());
                System.err.println("source_indexes="+session.indexes());
                System.err.println("query_metrics=" + result.metrics().counters());
            }
        }
    }
}
