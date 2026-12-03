package io.euphorya.connectors.parquet;
import io.euphorya.source.*;
import java.nio.file.Path;
import java.util.Set;
public final class ParquetFileProvider implements FileTableProvider {
    public SourceSpec.Kind kind(){return SourceSpec.Kind.PARQUET;}
    public Set<String> extensions(){return Set.of("parquet","parq");}
    public TableSource discover(Path file,long indexBytes,QueryBudget budget){return ParquetTableSource.discover(file,budget);}
}
