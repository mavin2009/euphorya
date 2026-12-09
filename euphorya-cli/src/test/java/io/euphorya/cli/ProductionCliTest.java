package io.euphorya.cli;

import io.euphorya.cli.command.Serve;
import io.euphorya.server.ServerConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ProductionCliTest {
    @TempDir Path directory;
    @Test void fileQueriesReturnRdfAndPropertyGraphsWithoutChangingTheFile() throws Exception {
        var file = directory.resolve("events.csv"); String csv = "id,value\n1,First\n2,Second\n"; Files.writeString(file, csv);
        for (String language : List.of("sparql", "cypher-graph")) {
            String query = language.equals("sparql")
                    ? "CONSTRUCT {?r <urn:copy> ?v} WHERE {?r <urn:euphorya:lake:file/rows/column/value> ?v}"
                    : "MATCH (n:rows) RETURN n";
            var output = new java.io.ByteArrayOutputStream(); var previous = System.out;
            try { System.setOut(new java.io.PrintStream(output)); Main.main(new String[]{"query-file", file.toString(), language, query}); }
            finally { System.setOut(previous); }
            assertTrue(output.toString().contains("First")); assertTrue(output.toString().contains("Second"));
            if (language.equals("sparql")) assertEquals(2, io.euphorya.rdf.io.RdfDocuments.parse(output.toByteArray(), "ntriples", "urn:base:", 1 << 20, 10, () -> {}).size());
        }
        assertEquals(csv, Files.readString(file));
    }
    @Test void fileQueriesAcceptExplicitKeysInBothLanguages() throws Exception {
        var file=directory.resolve("events.csv");Files.writeString(file,"document,revision,value\nA,1,First\nA,2,Second\n");
        for(String language:List.of("sparql","cypher")){
            var query=language.equals("sparql")?"SELECT ?v WHERE {?r <urn:euphorya:lake:file/rows/column/value> ?v}":"MATCH (n:rows) RETURN n.value AS v";
            var output=new java.io.ByteArrayOutputStream();var previous=System.out;
            try{System.setOut(new java.io.PrintStream(output));Main.main(new String[]{"query-file",file.toString(),language,query,"--key-columns=document,revision"});}
            finally{System.setOut(previous);}
            assertTrue(output.toString().contains("First"));assertTrue(output.toString().contains("Second"));
            for(String option:List.of("--key-columns=","--key-columns=document,document","--key-columns=missing","--unknown=document"))
                assertThrows(IllegalArgumentException.class,()->Main.main(new String[]{"query-file",file.toString(),language,query,option}));
        }
    }

    @Test void syntheticCommandsAreNotProductionEntryPoints() {
        for(String command:List.of("lake-demo","explain-demo","benchmark-demo","benchmark-graph",
                "benchmark-reuse","benchmark-distinct","benchmark-projection")) {
            var failure=assertThrows(IllegalArgumentException.class,()->Main.main(new String[]{command}));
            assertTrue(failure.getMessage().startsWith("Usage:"));
        }
    }

    @Test void missingUserFileFailsForBothQueryLanguagesWithoutCreatingData() {
        var file=directory.resolve("not-present.csv");
        for(String language:List.of("sparql","cypher"))
            assertThrows(RuntimeException.class,()->Main.main(new String[]{"query-file",file.toString(),language,
                    language.equals("sparql")?"SELECT ?s WHERE {?s ?p ?o}":"MATCH (n:rows) RETURN n"}));
        assertFalse(Files.exists(file));
        try(var files=Files.list(directory)){assertEquals(0,files.count());}
        catch(java.io.IOException failure){throw new java.io.UncheckedIOException(failure);}
    }

    @Test void configuredMissingServerSourceDoesNotFallBackToAnEmptyOrSampleStore() {
        var file=directory.resolve("not-present.csv");var properties=new Properties();
        properties.setProperty("source.file",file.toString());properties.setProperty("server.port","0");
        assertThrows(RuntimeException.class,()->{
            try(var server=Serve.start(ServerConfiguration.from(properties))){
                fail("A missing configured source must prevent startup");
            }
        });
        assertFalse(Files.exists(file));
    }
}
