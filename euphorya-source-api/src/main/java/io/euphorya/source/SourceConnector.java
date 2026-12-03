package io.euphorya.source;

import io.euphorya.algebra.LogicalPlan;
import io.euphorya.model.QueryRow;
import io.euphorya.algebra.ParsedQuery;
import io.euphorya.model.CloseableIterator;
import java.util.List;
import java.util.Set;

/** Read-only federation SPI. It deliberately has no KeyValueStore or ingest handle. */
public interface SourceConnector {
    SourceSpec.Kind kind();
    /** No I/O-heavy scans during optimization; use metadata or explicit unknown estimates. */
    Negotiation negotiate(SourceSpec source, VirtualGraphMapping mapping, ParsedQuery requested);
    ReadSession open(SourceSpec source, QueryBudget budget);

    enum Consistency { PINNED_FILE_VERSION, SOURCE_SNAPSHOT, BEST_EFFORT }
    record Snapshot(String version, Consistency consistency) {}
    /** Token is connector-private, versioned, and must never contain credentials. */
    record ScanToken(String formatVersion, String payload) {}
    /** A residual consumes the returned variables. Prefilters never replace exact residuals.
     * An accepted subtree plus residual MUST be equivalent to requested, including bags/errors.
     * Required inputs, not just final projection variables, must remain available.
     */
    record Negotiation(ScanToken scan, Set<String> returnedVariables,
                       List<LogicalPlan> exactAccepted, List<LogicalPlan> residual,
                       List<String> conservativePrefilters, List<String> reasons) {
        public Negotiation {
            returnedVariables = Set.copyOf(returnedVariables);
            exactAccepted = List.copyOf(exactAccepted); residual = List.copyOf(residual);
            conservativePrefilters = List.copyOf(conservativePrefilters); reasons = List.copyOf(reasons);
        }
    }
    interface ReadSession extends AutoCloseable {
        Snapshot snapshot();
        CloseableIterator<QueryRow> scan(ScanToken token);
        @Override void close();
    }
}
