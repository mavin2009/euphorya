package io.euphorya.conformance.support;

import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.io.*;
import java.util.*;

/** Test-owned evidence; any assertion or exception remains a failing JUnit test. */
public final class Evidence {
    private static final Map<String,SortedMap<String,String>> records=new HashMap<>();
    @FunctionalInterface public interface Check { void run() throws Exception; }
    public static synchronized void reset(String suite) throws IOException {
        records.put(suite,new TreeMap<>());Files.createDirectories(Path.of("target/conformance"));
        Files.deleteIfExists(Path.of("target/conformance",suite+".tsv"));
    }
    public static void check(String suite,String id,Check action) throws Exception {
        check(suite,id,"passed",action);
    }
    public static void check(String suite,String id,String expectedOutcome,Check action) throws Exception {
        if(!Set.of("passed","unsupported").contains(expectedOutcome))throw new IllegalArgumentException("Invalid expected outcome");
        try {action.run();record(suite,id,expectedOutcome);}
        catch(Exception|AssertionError e){record(suite,id,"failed");throw e;}
    }
    private static synchronized void record(String suite,String id,String outcome) throws IOException {
        if(id.contains("\t")||id.contains("\n"))throw new IllegalArgumentException("Invalid test identifier");
        records.get(suite).put(id,outcome);
        var lines=new ArrayList<String>();records.get(suite).forEach((key,value)->lines.add(key+"\t"+value));
        Files.write(Path.of("target/conformance",suite+".tsv"),lines,StandardCharsets.UTF_8);
    }
}
