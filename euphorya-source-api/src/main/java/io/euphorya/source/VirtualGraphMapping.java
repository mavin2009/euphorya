package io.euphorya.source;

/** Two graph models may describe the same source without copying source data. */
public sealed interface VirtualGraphMapping permits GraphMapping, PropertyGraphMapping {
    String id();
    String sourceId();
    String relation();
}
