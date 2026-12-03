package io.euphorya.source;
import io.euphorya.source.internal.projection.ProjectedScanSource;

import io.euphorya.model.CloseableIterator;
import io.euphorya.model.QueryRow;
import io.euphorya.model.QueryValue;
import java.util.Map;
import java.util.Set;

/** Repeatable scan over a pinned source snapshot. Index lookups return the complete
 * matching relation, preserving bags. The current RDF implementation is fully bound.
 */
public interface ScanSource {
    Set<String> variables();
    /** Each listed variable supports binding; a source may combine bindings with constant predicates. */
    Set<String> lookupVariables();
    /** Relative work estimate including lookup setup and candidate examination, not milliseconds. */
    default double lookupCost(String variable) {
        var stats = statistics();
        return 1 + stats.estimatedRows() / Math.max(1, stats.distinct().getOrDefault(variable, 1d));
    }
    /** One-time relative work to construct a demanded source index; never performed during planning. */
    default double lookupSetupCost(String variable) { return 0; }
    Statistics statistics();
    /** Bag-preserving output projection; all original matching constraints still apply.
     * Implementations may push this into their reader. The default only trims returned rows.
     * The resulting source accepts bindings only on its advertised output variables.
     */
    default ScanSource project(Set<String> required) { return ProjectedScanSource.create(this, required); }
    CloseableIterator<QueryRow> open(Map<String, QueryValue> bindings, QueryBudget budget, QueryMetrics metrics);
    record Statistics(long estimatedRows, Map<String, Double> distinct) {
        public Statistics { distinct = Map.copyOf(distinct); }
    }
}
