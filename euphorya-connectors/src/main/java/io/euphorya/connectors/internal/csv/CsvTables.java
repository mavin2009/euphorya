package io.euphorya.connectors.internal.csv;

import io.euphorya.source.*;
import java.nio.file.*;
import java.util.*;
import java.io.*;

public final class CsvTables {
    private CsvTables() {}
    public static TableSource discovered(Path path, boolean indexed, long indexBytes) {
        var pinned = CsvFiles.attributes(path);
        try (var parser = CsvFiles.open(path, 0, null, false)) {
            var schema = new LinkedHashMap<String, TableSource.Type>();
            parser.getHeaderNames().forEach(c -> schema.put(c, TableSource.Type.TEXT));
            CsvFiles.unchanged(path, pinned);
            var keys = schema.containsKey("id") ? List.of("id") : List.<String>of();
            return new CsvTable(path, schema, indexed ? Set.copyOf(keys) : Set.of(), indexBytes, keys);
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }
    public static TableSource automatic(Path path,long indexBytes,QueryBudget budget) {
        if(indexBytes<=0)throw new IllegalArgumentException("Positive index budget required");
        return new CsvTable(path,CsvProfile.discover(path,budget),indexBytes);
    }
    public static TableSource declared(Path path,Map<String,TableSource.Type> schema,Set<String> columns,long bytes) {
        return new CsvTable(path,schema,columns,bytes,List.of());
    }
}
