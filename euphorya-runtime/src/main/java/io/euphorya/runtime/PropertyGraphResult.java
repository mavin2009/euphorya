package io.euphorya.runtime;

import io.euphorya.source.PropertyGraphSource;
import io.euphorya.source.QueryMetrics;
import java.util.List;

/** Immutable detached graph. Building it is query-budget bounded; the caller owns its lifetime. */
public record PropertyGraphResult(List<PropertyGraphSource.Node> nodes,
                                  List<PropertyGraphSource.Edge> edges, QueryMetrics metrics) {
    public PropertyGraphResult { nodes = List.copyOf(nodes); edges = List.copyOf(edges); }
}
