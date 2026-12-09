package io.euphorya.source;

import java.util.EnumMap;
import java.util.Map;

/** Query-local counters; cursors and this object are confined to their consuming thread. */
public final class QueryMetrics {
    public enum Counter { CONSTRUCTED_TRIPLES, CONSTRUCTED_NODES, CONSTRUCTED_EDGES, TEXT_SCAN_ROWS, TEXT_INDEX_LOOKUPS, TEXT_INDEX_CANDIDATES, ENRICHMENT_RESOLUTIONS, ENRICHMENT_CACHE_HITS, ENRICHMENT_CACHE_EVICTIONS, ENRICHMENT_CACHE_BYPASSES, ENRICHMENT_AMBIGUOUS, ENRICHMENT_UNMATCHED, ENRICHMENT_REFERENCE_ROWS, FILTER_TESTS, SORT_INPUT_ROWS, SORT_RETAINED_ROWS, RDF_BATCHES, RDF_BATCH_REQUESTS, BATCH_JOIN_INPUT_ROWS, SCANS, LOOKUPS, EXAMINED, SCAN_ROWS, HASH_BUILD_ROWS, JOIN_CANDIDATES, RESULT_ROWS, CURSORS_OPENED, CURSORS_CLOSED,
        MEMO_HITS, MEMO_MISSES, MEMO_EVICTIONS, MEMO_BYPASSES, SEMI_MATCHES, SCAN_VALUES, TABLE_SCANS, TABLE_BATCHES, TABLE_BATCH_REQUESTS, SQL_BATCH_READS, TABLE_ROWS, TABLE_VALUES, SQL_PUSHDOWNS, SQL_PREPARES, SQL_STATEMENT_REUSES, SQL_STATEMENT_EVICTIONS, NODE_SCANS, EDGE_LOOKUPS, SOURCE_INDEX_LOOKUPS, SOURCE_INDEX_CANDIDATES, SOURCE_INDEX_BUILDS, SOURCE_INDEX_BUILD_ROWS, SOURCE_INDEX_PUBLICATIONS, SOURCE_INDEX_ABORTS, SOURCE_INDEX_FALLBACKS, SOURCE_CARDINALITY_COMPLETIONS, SOURCE_CARDINALITY_PUBLICATIONS, SOURCE_CARDINALITY_DISCARDS, SOURCE_BYTES, ROW_GROUPS_READ, ROW_GROUPS_SKIPPED }
    private static final Counter[] KEYS = Counter.values();
    private final long[] counters = new long[KEYS.length];
    private final boolean[] touched = new boolean[KEYS.length];
    private long retainedBytes, peakBytes;
    public void increment(Counter counter) { add(counter,1); }
    public void add(Counter counter, long amount) {
        if (amount < 0) throw new IllegalArgumentException("Negative counter increment");
        int index = counter.ordinal();
        counters[index] += amount;
        touched[index] = true;
    }
    public long count(Counter counter) { return counter == null ? 0 : counters[counter.ordinal()]; }
    public Map<Counter, Long> counters() {
        var snapshot = new EnumMap<Counter, Long>(Counter.class);
        for (int i = 0; i < KEYS.length; i++) if (touched[i]) snapshot.put(KEYS[i], counters[i]);
        return Map.copyOf(snapshot);
    }
    public long retainedBytes() { return retainedBytes; }
    public long peakBytes() { return peakBytes; }
    public void retainedBytes(long value) { retainedBytes = value; peakBytes = Math.max(peakBytes, value); }
}
