package io.euphorya.runtime;

import java.util.List;

/** Applied from inner to outer without moving DISTINCT or LIMIT across projection. */
public sealed interface ResultStage {
    record Project(List<String> variables) implements ResultStage { public Project { variables = List.copyOf(variables); } }
    record Distinct() implements ResultStage {}
    record Slice(long offset, long limit) implements ResultStage {
        public Slice { if (offset < 0 || limit < 0) throw new IllegalArgumentException("Negative slice"); }
    }
}
