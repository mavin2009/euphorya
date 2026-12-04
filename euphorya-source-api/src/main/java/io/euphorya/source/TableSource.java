package io.euphorya.source;
import io.euphorya.model.*;
import java.util.*;
/** Read-only typed table factory. Opening pins one source-local view; no storage or ingest API. */
public interface TableSource {
    enum Consistency { FILE_GENERATION_CHECKED, SOURCE_TRANSACTION }
    enum Type { TEXT, INTEGER, FLOATING, BOOLEAN, DECIMAL }
    Map<String,Type> schema();
    /** Text columns whose values are absolute RDF entity IRIs, rather than string literals. */
    default Set<String> iriColumns() { return Set.of(); }
    /** Discovery work is distinct from query scans and index construction. */
    default long discoveryRows() { return 0; }
    default long discoveryBytes() { return 0; }
    record AccessInfo(Set<String> indexedColumns, Set<String> onDemandColumns, long pruningUnits) {
        public AccessInfo { indexedColumns=Set.copyOf(indexedColumns);onDemandColumns=Set.copyOf(onDemandColumns); }
    }
    /** Metadata only. An empty key requires an application-declared identity for automatic mapping. */
    default List<String> primaryKey() { return List.of(); }
    default List<ForeignKey> foreignKeys() { return List.of(); }
    record ForeignKey(String name, List<String> columns, String targetRelation, List<String> targetColumns) {
        public ForeignKey {
            Objects.requireNonNull(name); Objects.requireNonNull(targetRelation);
            columns = List.copyOf(columns); targetColumns = List.copyOf(targetColumns);
            if (name.isBlank() || columns.isEmpty() || columns.size() != targetColumns.size())
                throw new IllegalArgumentException("Named foreign key with matching column arity required");
        }
    }
    /** Source-owned auxiliary index accounting, separate from per-query retained state. */
    record IndexInfo(State state, long buildRows, long retainedBytes, Map<String,Long> distinctValues) {
        public enum State { NONE, READY, BUDGET_FALLBACK }
        public IndexInfo { distinctValues = Map.copyOf(distinctValues); }
        public static IndexInfo none() { return new IndexInfo(State.NONE, 0, 0, Map.of()); }
    }
    /** Constant-sized, snapshot-local evidence; no sampled/filtered count is called exact. */
    record CardinalityInfo(OptionalLong exactRows, long completedScans, long discardedScans) {
        public enum Confidence { UNKNOWN, EXACT_SCAN }
        public CardinalityInfo {
            Objects.requireNonNull(exactRows);
            if (exactRows.isPresent() && exactRows.getAsLong() < 0 || completedScans < 0 || discardedScans < 0)
                throw new IllegalArgumentException("Negative cardinality evidence");
        }
        public Confidence confidence() { return exactRows.isPresent() ? Confidence.EXACT_SCAN : Confidence.UNKNOWN; }
        public static CardinalityInfo none() { return new CardinalityInfo(OptionalLong.empty(), 0, 0); }
    }
    /** A physical read may combine up to this many requests; scalar fallback is always available. */
    record BatchAccess(int maxRequestsPerRead) {
        public BatchAccess {
            if (maxRequestsPerRead < 1 || maxRequestsPerRead > 64) throw new IllegalArgumentException("Invalid batch width");
        }
    }
    /** Zero-based input request ordinal; duplicate requests and duplicate rows retain multiplicity. */
    record ProbeRow(int requestIndex, Map<String,GraphValue> values) {
        public ProbeRow {
            if (requestIndex < 0) throw new IllegalArgumentException("Negative request ordinal");
            values = Map.copyOf(values);
        }
    }
    Snapshot open(QueryBudget budget);
    interface Snapshot extends AutoCloseable {
        String version();
        /** Validate liveness/generation before returning a reusable source-local data identity. */
        default Optional<DataVersion> dataVersion() { return Optional.empty(); }
        /** Metadata-only revision; publication/fallback may change it without changing source data. */
        default PlanningVersion planningVersion() { return PlanningVersion.snapshot(version()); }
        Consistency consistency();
        Map<String,Type> schema();
        default CardinalityInfo cardinalityInfo() { return CardinalityInfo.none(); }
        default long estimatedRows() { return 10_000; }
        default IndexInfo indexInfo() { return IndexInfo.none(); }
        /** Only advertise selective physical access that exists in this pinned snapshot. */
        default Set<String> indexedColumns() { return indexInfo().distinctValues().keySet(); }
        /** Available lookup paths, including bounded on-demand construction. Must remain exact on fallback. */
        default Set<String> lookupColumns() { return indexedColumns(); }
        default AccessInfo accessInfo() {
            var pending=new HashSet<>(lookupColumns());pending.removeAll(indexedColumns());
            return new AccessInfo(indexedColumns(),pending,0);
        }
        /** One-time work before selective lookups become available; zero for existing indexes. */
        default double lookupSetupCost(String column) { return 0; }
        default double estimatedLookupRows(String column) {
            return estimatedRows() / (double)Math.max(1, indexInfo().distinctValues().getOrDefault(column, 1L));
        }
        /** Exact equality is rechecked by mappings. SQL may push it down conservatively. */
        CloseableIterator<Map<String,GraphValue>> scan(Set<String> columns, Map<String,GraphValue> equalities,
                                                     QueryBudget budget, QueryMetrics metrics);
        default BatchAccess batchAccess() { return new BatchAccess(1); }
        /** Exact correlated equality probes, at most 64 requests. Each request must bind 1..64 columns.
         * Missing matches emit no row. Explicit Null matches a null cell; it is not an unbound variable.
         * Output order is unspecified. Close on early termination; errors never silently retry a partial batch.
         */
        default CloseableIterator<ProbeRow> scanBatch(Set<String> columns, List<Map<String,GraphValue>> probes,
                                                      QueryBudget budget, QueryMetrics metrics) {
            return io.euphorya.source.support.ScalarTableBatch.open(this, columns, probes, budget, metrics);
        }
        void close();
    }
}
