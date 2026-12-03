package io.euphorya.source;

import java.util.List;
import java.util.Objects;

/** Exact result identity, independent of planner/index revisions. Sources must validate liveness
 * and file generation before returning it. Dependencies describe source-local snapshots, not a
 * distributed transaction. Unknown/unverifiable sources must decline result reuse.
 */
public record DataVersion(String snapshot, List<DataVersion> dependencies) {
    public DataVersion { Objects.requireNonNull(snapshot); dependencies = List.copyOf(dependencies); }
    public static DataVersion snapshot(String version) { return new DataVersion(version, List.of()); }
}
