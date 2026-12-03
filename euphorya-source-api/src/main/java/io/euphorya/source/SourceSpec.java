package io.euphorya.source;

import java.net.URI;
import java.util.Map;
import java.util.Objects;

/** Catalog metadata only. Credentials are references resolved outside the planner. */
public record SourceSpec(String id, Kind kind, URI location, Map<String, String> options) {
    public enum Kind { CSV, PARQUET, GEOPARQUET, JDBC }
    public SourceSpec {
        if(id==null||id.isBlank())throw new IllegalArgumentException("Source ID required");
        Objects.requireNonNull(kind); Objects.requireNonNull(location);
        options = Map.copyOf(options);
    }
}
