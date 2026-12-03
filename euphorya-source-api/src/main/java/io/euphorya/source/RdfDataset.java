package io.euphorya.source;
import io.euphorya.algebra.LogicalPlan;
/** A repeatable RDF graph view; source handles belong to this dataset/snapshot. */
public interface RdfDataset {
    String name();
    String version();
    /** Metadata-only plan identity; override when access capabilities or estimates change. */
    default PlanningVersion planningVersion() { return PlanningVersion.snapshot(version()); }
    /** Conservative dependency version for every pattern the query can read, including OPTIONAL.
     * Implementations may narrow dependencies using metadata only; the default tracks the whole view.
     */
    default PlanningVersion planningVersion(java.util.List<LogicalPlan.Match> patterns) { return planningVersion(); }
    ScanSource source(LogicalPlan.Match pattern);
}
