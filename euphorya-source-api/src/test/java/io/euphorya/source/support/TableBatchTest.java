package io.euphorya.source.support;

import io.euphorya.model.*;
import io.euphorya.source.*;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static io.euphorya.source.QueryMetrics.Counter.*;
import static org.junit.jupiter.api.Assertions.*;

class TableBatchTest {
    private static QueryBudget budget() { return new QueryBudget(1L << 20, 0, Instant.MAX, () -> false); }
    private static Map<String,GraphValue> key(long id) { return Map.of("id", new GraphValue.Integer(id)); }
    private static List<TableSource.ProbeRow> read(TableSource.Snapshot table, Set<String> columns,
            List<Map<String,GraphValue>> probes, QueryMetrics metrics) {
        try (var cursor = table.scanBatch(columns, probes, budget(), metrics)) {
            var result = new ArrayList<TableSource.ProbeRow>(); cursor.forEachRemaining(result::add); return result;
        }
    }
    private static void released(QueryMetrics metrics) {
        assertEquals(0, metrics.retainedBytes()); assertEquals(metrics.count(CURSORS_OPENED), metrics.count(CURSORS_CLOSED));
    }
    @Test void scalarFallbackCorrelatesDuplicatesNullsAndEmptyProjections() {
        var metrics = new QueryMetrics();
        try (var table = new Fixture()) {
            var probes = List.of(key(1), key(1), key(9), Map.of("name", (GraphValue)GraphValue.Null.INSTANCE));
            var rows = read(table, Set.of("name"), probes, metrics);
            assertEquals(List.of(0, 0, 1, 1, 3), rows.stream().map(TableSource.ProbeRow::requestIndex).toList());
            assertEquals(4, rows.stream().filter(r -> r.values().equals(Map.of("name", new GraphValue.Text("Ada")))).count());
            assertEquals(GraphValue.Null.INSTANCE, rows.getLast().values().get("name"));
            assertEquals(List.of(new TableSource.ProbeRow(0, Map.of()), new TableSource.ProbeRow(0, Map.of())),
                    read(table, Set.of(), List.of(key(1)), metrics));
            assertEquals(1, table.batchAccess().maxRequestsPerRead()); assertEquals(5, table.opens);
        }
        released(metrics);
    }
    @Test void requestsAreFrozenAndOpeningIsLazy() {
        var metrics = new QueryMetrics();
        try (var table = new Fixture()) {
            var binding = new HashMap<>(key(1)); var probes = new ArrayList<Map<String,GraphValue>>(); probes.add(binding);
            var columns = new HashSet<>(Set.of("name"));
            try (var cursor = table.scanBatch(columns, probes, budget(), metrics)) {
                binding.put("id", new GraphValue.Integer(2)); probes.clear(); columns.clear();
                assertEquals(0, table.opens); assertTrue(metrics.retainedBytes() > 0);
                assertEquals(Map.of("name", new GraphValue.Text("Ada")), cursor.next().values());
            }
        }
        released(metrics);
    }
    @Test void cancellationAndReadFailureReleaseBatchAndScalarCursor() {
        var metrics = new QueryMetrics(); var cancel = new AtomicBoolean();
        try (var table = new Fixture()) {
            var b = new QueryBudget(1L << 20, 0, Instant.MAX, cancel::get);
            try (var cursor = table.scanBatch(Set.of("name"), List.of(key(1), key(2)), b, metrics)) {
                cursor.next(); cancel.set(true); assertThrows(IllegalStateException.class, cursor::hasNext);
            }
            assertEquals(1, table.opens); released(metrics);
            table.failRead = true;
            assertThrows(IllegalStateException.class, () -> read(table, Set.of(), List.of(key(1)), metrics));
        }
        released(metrics);
    }
    @Test void snapshotCloseOwnsUnopenedAndPartiallyReadBatches() {
        for (boolean consume : List.of(false, true)) {
            var metrics = new QueryMetrics(); var table = new Fixture();
            var cursor = table.scanBatch(Set.of(), List.of(key(1), key(2)), budget(), metrics);
            if (consume) cursor.next();
            table.close(); assertFalse(cursor.hasNext()); cursor.close(); released(metrics);
            assertEquals(consume ? 1 : 0, table.opens);
        }
    }
    @Test void validationAndBudgetFailuresPerformNoReads() {
        var metrics = new QueryMetrics();
        try (var table = new Fixture()) {
            for (var probes : List.of(List.<Map<String,GraphValue>>of(Map.of()), Collections.nCopies(65, key(1)),
                    List.of(Map.<String,GraphValue>of("unknown", new GraphValue.Integer(1))),
                    List.of(Map.<String,GraphValue>of("id", new GraphValue.Sequence(List.of()))),
                    List.of(Map.<String,GraphValue>of("id", new GraphValue.Floating(Double.NaN)))))
                assertThrows(IllegalArgumentException.class, () -> table.scanBatch(Set.of(), probes, budget(), metrics));
            assertThrows(IllegalArgumentException.class, () -> table.scanBatch(Set.of("unknown"), List.of(key(1)), budget(), metrics));
            var tiny = new QueryBudget(300, 0, Instant.MAX, () -> false);
            assertThrows(IllegalStateException.class, () -> table.scanBatch(Set.of(), List.of(key(1)), tiny, metrics));
            assertEquals(0, table.opens);
        }
        released(metrics);
    }
    @Test void emptyBatchDoesNotReadOrObserveCardinality() {
        var metrics = new QueryMetrics(); var fixture = new Fixture();
        try (var table = ObservedTableSnapshot.observe(fixture)) {
            assertTrue(read(table, Set.of(), List.of(), metrics).isEmpty());
            assertEquals(0, fixture.opens);
            assertEquals(2, read(table, Set.of("id"), List.of(key(1)), metrics).size());
            assertEquals(0, table.cardinalityInfo().completedScans());
            assertTrue(table.cardinalityInfo().exactRows().isEmpty());
        }
        released(metrics);
    }
    @Test void closeFailureStillReleasesRetainedRequests() {
        var metrics = new QueryMetrics();
        try (var table = new Fixture()) {
            table.failClose = true;
            var cursor = table.scanBatch(Set.of(), List.of(key(1)), budget(), metrics); cursor.next();
            assertThrows(IllegalStateException.class, cursor::close);
        }
        released(metrics);
    }
    /** Deliberately returns a conservative superset, including duplicate physical rows. */
    private static final class Fixture extends AbstractTableSnapshot {
        int opens; boolean failRead, failClose;
        Fixture() { super(Map.of("id", TableSource.Type.INTEGER, "name", TableSource.Type.TEXT)); }
        public String version() { return "fixed"; }
        public TableSource.Consistency consistency() { return TableSource.Consistency.FILE_GENERATION_CHECKED; }
        public CloseableIterator<Map<String,GraphValue>> scan(Set<String> columns, Map<String,GraphValue> bindings,
                                                              QueryBudget budget, QueryMetrics metrics) {
            validate(columns, bindings); opens++;
            var rows = List.of(Map.<String,GraphValue>of("id", new GraphValue.Integer(1), "name", new GraphValue.Text("Ada")),
                    Map.<String,GraphValue>of("id", new GraphValue.Integer(1), "name", new GraphValue.Text("Ada")),
                    Map.<String,GraphValue>of("id", new GraphValue.Integer(2), "name", GraphValue.Null.INSTANCE)).iterator();
            return track(new SourceCursor<Map<String,GraphValue>>(budget, metrics) {
                protected Map<String,GraphValue> fetch() {
                    check(); if (failRead) throw new IllegalStateException("read");
                    if (!rows.hasNext()) return null;
                    var row = new HashMap<>(rows.next()); row.keySet().retainAll(columns); return Map.copyOf(row);
                }
                protected void release() { untrack(this); if (failClose) throw new IllegalStateException("close"); }
            });
        }
    }
}
