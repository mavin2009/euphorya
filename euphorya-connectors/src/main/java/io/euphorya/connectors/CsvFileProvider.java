package io.euphorya.connectors;
import io.euphorya.source.*;
import java.nio.file.Path;
import java.util.Set;
public final class CsvFileProvider implements FileTableProvider {
    public SourceSpec.Kind kind(){return SourceSpec.Kind.CSV;}
    public Set<String> extensions(){return Set.of("csv");}
    public TableSource discover(Path file,long indexBytes,QueryBudget budget){return new CsvConnector().automaticTable(file,indexBytes,budget);}
}
