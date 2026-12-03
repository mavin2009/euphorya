package io.euphorya.connectors;
import io.euphorya.source.SourceSpec;
/** Legacy AST negotiation remains unsupported. Executable file discovery is supplied by
 * the optional euphorya-connectors-parquet artifact through TableFiles. */
public final class ParquetConnector extends ConnectorStub {
    @Override public SourceSpec.Kind kind() { return SourceSpec.Kind.PARQUET; }
}
