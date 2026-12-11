package io.euphorya.cli;
import io.euphorya.cli.command.FileQuery;
import io.euphorya.cli.command.Serve;

import io.euphorya.engine.EuphoryaEngine;
import io.euphorya.algebra.QueryRequest;

public final class Main {
    private Main() {}
    public static void main(String[] args) throws Exception {
        if (args.length == 3 && args[0].equals("reconcile-file")) {
            io.euphorya.cli.command.ReconcileFile.run(args[1], args[2]);
        } else if (args.length >= 1 && args[0].equals("serve")) {
            Serve.run(args);
        } else if ((args.length == 4 || args.length == 5) && (args[0].equals("query-csv") || args[0].equals("query-file"))) {
            var keys=java.util.List.<String>of();
            if(args.length==5){
                if(!args[4].startsWith("--key-columns=")||args[4].substring(14).isBlank())
                    throw new IllegalArgumentException("Expected --key-columns=column[,column...]");
                keys=java.util.Arrays.stream(args[4].substring(14).split(",",-1)).map(String::trim).toList();
                if(keys.size()>64||keys.stream().anyMatch(String::isBlank)||new java.util.HashSet<>(keys).size()!=keys.size())
                    throw new IllegalArgumentException("Require 1..64 distinct, nonempty key columns");
            }
            FileQuery.run(args[1], args[2], args[3],keys);
        } else if (args.length == 2 && args[0].equals("parse")) {
            if (io.euphorya.sparql.SparqlFrontend.isConstruct(args[1], "urn:euphorya:base:"))
                System.out.println(new io.euphorya.sparql.SparqlFrontend().parseConstruct(QueryRequest.sparql(args[1], "urn:euphorya:base:")));
            else System.out.println(new EuphoryaEngine().parse(args[1], "urn:euphorya:base:"));
        } else if (args.length == 2 && args[0].equals("parse-cypher")) {
            System.out.println(new EuphoryaEngine().parse(QueryRequest.cypher(args[1], "default")));
        } else {
            throw new IllegalArgumentException("Usage: reconcile-file <file> <properties> | serve [--config file] [--port=8080] [--file=data.csv] [--key=value] | query-file (or query-csv) <file> <sparql|cypher|cypher-graph> '<query>' [--key-columns=column[,column...]] | parse 'SELECT/CONSTRUCT ...' | parse-cypher 'MATCH ... RETURN ...'");
        }
    }
}
