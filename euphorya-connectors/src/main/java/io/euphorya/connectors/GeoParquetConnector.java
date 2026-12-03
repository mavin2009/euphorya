package io.euphorya.connectors;
import io.euphorya.source.SourceSpec;
/** Planned: delegate Parquet I/O, validate geo metadata/CRS, bbox prefilter then exact geometry. */
public final class GeoParquetConnector extends ConnectorStub {
    @Override public SourceSpec.Kind kind() { return SourceSpec.Kind.GEOPARQUET; }
}
