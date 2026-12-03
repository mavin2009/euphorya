package io.euphorya.cli;
import io.euphorya.cli.command.FileQuery;
import io.euphorya.cli.command.Serve;
import io.euphorya.cli.demo.GraphAndLakeDemo;
import io.euphorya.cli.benchmark.QueryBenchmark;

import io.euphorya.engine.EuphoryaEngine;
import io.euphorya.algebra.QueryRequest;
import io.euphorya.planner.*;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class Main {
    private Main() {}
    public static void main(String[] args) throws Exception {
        if (args.length >= 1 && args[0].equals("serve")) {
            Serve.run(args);
        } else if (args.length == 4 && (args[0].equals("query-csv") || args[0].equals("query-file"))) {
            FileQuery.run(args[1], args[2], args[3]);
        } else if ((args.length == 1 || args.length == 2) && args[0].equals("benchmark-demo")) {
            QueryBenchmark.run(args.length == 2 ? Integer.parseInt(args[1]) : 10_000);
        } else if (args.length == 1 && args[0].equals("benchmark-reuse")) {
            QueryBenchmark.runReuse();
        } else if (args.length == 1 && args[0].equals("benchmark-distinct")) {
            QueryBenchmark.runDistinct();
        } else if (args.length == 1 && args[0].equals("benchmark-projection")) {
            QueryBenchmark.runProjection();
        } else if (args.length == 1 && args[0].equals("benchmark-graph")) {
            GraphAndLakeDemo.benchmarkGraph();
        } else if (args.length == 1 && args[0].equals("lake-demo")) {
            GraphAndLakeDemo.lake();
        } else if (args.length == 2 && args[0].equals("parse")) {
            System.out.println(new EuphoryaEngine().parse(args[1], "urn:euphorya:base:"));
        } else if (args.length == 2 && args[0].equals("parse-cypher")) {
            System.out.println(new EuphoryaEngine().parse(QueryRequest.cypher(args[1], "default")));
        } else if (args.length == 1 && args[0].equals("explain-demo")) {
            var people = new Relation("people", Set.of("person"), List.of(
                    new Relation.AccessPath("csv-full-scan", 100_000, 100_000, 64, Map.of("person", 100_000d))));
            var active = new Relation("active", Set.of("person"), List.of(
                    new Relation.AccessPath("jdbc-index", 100, 200, 32, Map.of("person", 100d))));
            var locations = new Relation("locations", Set.of("person", "place"), List.of(
                    new Relation.AccessPath("parquet-projected", 1_000_000, 200_000, 48, Map.of("person", 100_000d))));
            System.out.println("Illustrative metadata only; no sources are read or queried.");
            System.out.print(Explain.text(new CostPlanner().plan(List.of(people, active, locations), 64L << 20)));
        } else {
            throw new IllegalArgumentException("Usage: serve [--config file] [--port=8080] [--file=data.csv] [--key=value] | query-file (or query-csv) <file> <sparql|cypher> '<query>' | benchmark-demo [people] | benchmark-reuse | benchmark-distinct | benchmark-projection | benchmark-graph | lake-demo | explain-demo | parse 'SELECT ...' | parse-cypher 'MATCH ... RETURN ...'");
        }
    }
}
