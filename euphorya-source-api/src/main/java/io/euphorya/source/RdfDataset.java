package io.euphorya.source;
import io.euphorya.algebra.LogicalPlan;
/** A repeatable RDF graph view; source handles belong to this dataset/snapshot. */
public interface RdfDataset {
    String name();
    String version();
    /** Verified data identity for result reuse; unlike planningVersion this may check file metadata.
     * Default is fail-closed: implementing a scan alone does not authorize caching its results.
     */
    default java.util.Optional<DataVersion> dataVersion(java.util.List<LogicalPlan.Match> patterns) { return java.util.Optional.empty(); }
    /** Metadata-only plan identity; override when access capabilities or estimates change. */
    default PlanningVersion planningVersion() { return PlanningVersion.snapshot(version()); }
    /** Conservative dependency version for every pattern the query can read, including OPTIONAL.
     * Implementations may narrow dependencies using metadata only; the default tracks the whole view.
     */
    default PlanningVersion planningVersion(java.util.List<LogicalPlan.Match> patterns) { return planningVersion(); }
    ScanSource source(LogicalPlan.Match pattern);
    /** Metadata-only ordered access. Returned rows must cover every match satisfying the supplied
     * filters and be ordered exactly by the requested keys. Callers retain all residual filters.
     * Unsupported ordering/filters return empty; providers must never build indexes here.
     */
    default java.util.Optional<ScanSource> orderedSource(LogicalPlan.Match pattern,
            java.util.List<io.euphorya.algebra.SolutionModifier.Key> keys,
            java.util.List<io.euphorya.algebra.RdfExpression> filters) {return java.util.Optional.empty();}
    /** A distinct normalized text access path; a provider can expose postings and selectivity here. */
    default ScanSource textSource(TextMatch match) {return match.fallback(this);}
}
