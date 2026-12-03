package io.euphorya.source;

import java.util.List;
import java.util.Objects;

/**
 * Metadata-only identity for reusable plans. Snapshot identity and access metadata evolve separately.
 * Sources advance accessRevision when costs/capabilities change; in-flight builds do not advance it.
 * Composite views retain ordered dependency versions rather than a lossy hash or concatenated token.
 * Reading a version must not scan data, build indexes or perform remote I/O.
 */
public record PlanningVersion(String snapshot, long accessRevision, List<PlanningVersion> dependencies) {
    public PlanningVersion {
        Objects.requireNonNull(snapshot);
        if (accessRevision < 0) throw new IllegalArgumentException("Negative access revision");
        dependencies = List.copyOf(dependencies);
    }

    public static PlanningVersion snapshot(String version) {
        return new PlanningVersion(version, 0, List.of());
    }
}
