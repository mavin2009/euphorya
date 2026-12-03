package io.euphorya.cli;
import io.euphorya.cli.command.FileQuery;
import io.euphorya.cli.command.Serve;

import io.euphorya.engine.EuphoryaEngine;
import io.euphorya.algebra.QueryRequest;

public final class Main {
    private Main() {}
    public static void main(String[] args) throws Exception {
        if (args.length >= 1 && args[0].equals("serve")) {
            Serve.run(args);
        } else if (args.length == 4 && (args[0].equals("query-csv") || args[0].equals("query-file"))) {
            FileQuery.run(args[1], args[2], args[3]);
        } else if (args.length == 2 && args[0].equals("parse")) {
            System.out.println(new EuphoryaEngine().parse(args[1], "urn:euphorya:base:"));
        } else if (args.length == 2 && args[0].equals("parse-cypher")) {
            System.out.println(new EuphoryaEngine().parse(QueryRequest.cypher(args[1], "default")));
        } else {
            throw new IllegalArgumentException("Usage: serve [--config file] [--port=8080] [--file=data.csv] [--key=value] | query-file (or query-csv) <file> <sparql|cypher> '<query>' | parse 'SELECT ...' | parse-cypher 'MATCH ... RETURN ...'");
        }
    }
}
