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
