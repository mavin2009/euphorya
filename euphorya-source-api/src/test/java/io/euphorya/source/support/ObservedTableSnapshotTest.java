package io.euphorya.source.support;

import io.euphorya.model.CloseableIterator;
import io.euphorya.model.GraphValue;
import io.euphorya.source.*;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.euphorya.source.QueryMetrics.Counter.*;
import static org.junit.jupiter.api.Assertions.*;

class ObservedTableSnapshotTest {
    private static QueryBudget budget() { return budget(new AtomicBoolean()); }
    private static QueryBudget budget(AtomicBoolean cancel) { return new QueryBudget(1L << 20, 0, Instant.now().plusSeconds(30), cancel::get); }
    private static void scan(TableSource.Snapshot snapshot, QueryMetrics metrics) {
        try (var cursor = snapshot.scan(Set.of(), Map.of(), budget(), metrics)) { cursor.forEachRemaining(row -> {}); }
    }

    @Test void completeScansLearnBagCardinalityOnceAndDoNotReadDuringPlanning() {
        var source = new Fixture(); var metrics = new QueryMetrics();
        try (var snapshot = ObservedTableSnapshot.observe(source)) {
            assertSame(snapshot, ObservedTableSnapshot.observe(snapshot));
            var before = snapshot.planningVersion();
            assertEquals(10_000, snapshot.estimatedRows()); assertEquals(0, source.scans);
            scan(snapshot, metrics); var learned = snapshot.planningVersion();
            assertNotEquals(before, learned); assertEquals(3, snapshot.estimatedRows());
            assertEquals(OptionalLong.of(3), snapshot.cardinalityInfo().exactRows());
            assertEquals(TableSource.CardinalityInfo.Confidence.EXACT_SCAN, snapshot.cardinalityInfo().confidence());
            scan(snapshot, metrics); assertEquals(learned, snapshot.planningVersion());
            assertEquals(2, snapshot.cardinalityInfo().completedScans());
            assertEquals(2, metrics.count(SOURCE_CARDINALITY_COMPLETIONS));
            assertEquals(1, metrics.count(SOURCE_CARDINALITY_PUBLICATIONS));
            assertEquals(2, source.cursorCloses);
        }
        assertEquals(1, source.snapshotCloses);
        assertEquals(metrics.count(CURSORS_OPENED), metrics.count(CURSORS_CLOSED));
    }

    @Test void emptyTablesPublishZeroAndAlreadyCorrectEstimatesDoNotInvalidate() {
        for (int rows : List.of(0, 3)) {
            var source = new Fixture(); source.rows = rows; if (rows == 3) source.estimate = 3;
            var metrics = new QueryMetrics();
            try (var snapshot = ObservedTableSnapshot.observe(source)) {
                var before = snapshot.planningVersion(); scan(snapshot, metrics);
                assertEquals(rows, snapshot.estimatedRows());
                assertEquals(rows == 0 ? 1 : 0, metrics.count(SOURCE_CARDINALITY_PUBLICATIONS));
                assertEquals(rows != 0, before.equals(snapshot.planningVersion()));
                assertEquals(OptionalLong.of(rows), snapshot.cardinalityInfo().exactRows());
            }
        }
    }

    @Test void partialAndCancelledScansDiscardTheirCounts() {
        var source = new Fixture(); var metrics = new QueryMetrics(); var cancel = new AtomicBoolean();
        try (var snapshot = ObservedTableSnapshot.observe(source)) {
            var before = snapshot.planningVersion();
            try (var cursor = snapshot.scan(Set.of(), Map.of(), budget(), metrics)) { cursor.next(); }
            try (var cursor = snapshot.scan(Set.of(), Map.of(), budget(cancel), metrics)) {
                cursor.next(); cancel.set(true); assertThrows(IllegalStateException.class, cursor::hasNext);
            }
            assertEquals(before, snapshot.planningVersion()); assertEquals(10_000, snapshot.estimatedRows());
            assertTrue(snapshot.cardinalityInfo().exactRows().isEmpty());
            assertEquals(2, snapshot.cardinalityInfo().discardedScans());
            assertEquals(2, metrics.count(SOURCE_CARDINALITY_DISCARDS));
            assertEquals(metrics.count(CURSORS_OPENED), metrics.count(CURSORS_CLOSED));
        }
    }

    @Test void filteredProbeCountsNeverBecomeTableEstimates() {
        var source = new Fixture(); var metrics = new QueryMetrics();
        try (var snapshot = ObservedTableSnapshot.observe(source)) {
            var before = snapshot.planningVersion();
            for (int i = 0; i < 100; i++) try (var cursor = snapshot.scan(Set.of(), Map.of("id", new GraphValue.Integer(i)), budget(), metrics)) {
                cursor.forEachRemaining(row -> {});
            }
            assertEquals(before, snapshot.planningVersion()); assertEquals(TableSource.CardinalityInfo.none(), snapshot.cardinalityInfo());
            assertEquals(0, metrics.count(SOURCE_CARDINALITY_COMPLETIONS));
        }
    }

    @Test void readCloseAndFinalCancellationFailuresDoNotPublish() {
        for (String failure : List.of("read", "close", "cancel-on-close")) {
            var source = new Fixture(); var cancel = new AtomicBoolean(); var metrics = new QueryMetrics();
            source.failRead = failure.equals("read"); source.failClose = failure.equals("close");
            if (failure.equals("cancel-on-close")) source.afterClose = () -> cancel.set(true);
            try (var snapshot = ObservedTableSnapshot.observe(source)) {
                var before = snapshot.planningVersion();
                assertThrows(IllegalStateException.class, () -> {
                    try (var cursor = snapshot.scan(Set.of(), Map.of(), budget(cancel), metrics)) { cursor.forEachRemaining(row -> {}); }
                });
                assertEquals(before, snapshot.planningVersion()); assertEquals(0, metrics.count(SOURCE_CARDINALITY_PUBLICATIONS));
                assertTrue(snapshot.cardinalityInfo().exactRows().isEmpty());
                assertEquals(1, snapshot.cardinalityInfo().discardedScans());
                assertEquals(1, source.cursorCloses);
            }
            assertEquals(1, source.snapshotCloses);
            assertEquals(metrics.count(CURSORS_OPENED), metrics.count(CURSORS_CLOSED));
        }
    }

    @Test void conflictingCompleteCountsFailTheSnapshotInsteadOfLearningMutableData() {
        var source = new Fixture(); var metrics = new QueryMetrics();
        try (var snapshot = ObservedTableSnapshot.observe(source)) {
            scan(snapshot, metrics); source.rows++;
            assertThrows(IllegalStateException.class, () -> scan(snapshot, metrics));
            assertThrows(IllegalStateException.class, snapshot::estimatedRows);
            assertThrows(IllegalStateException.class, () -> snapshot.scan(Set.of(), Map.of(), budget(), metrics));
            assertEquals(1, metrics.count(SOURCE_CARDINALITY_PUBLICATIONS));
            assertEquals(1, metrics.count(SOURCE_CARDINALITY_DISCARDS));
        }
    }

    @Test void sourceGenerationChangeAtClosePreventsPublication() {
        var source = new Fixture(); var metrics = new QueryMetrics(); source.afterClose = () -> source.version = "changed";
        try (var snapshot = ObservedTableSnapshot.observe(source)) {
            assertThrows(IllegalStateException.class, () -> scan(snapshot, metrics));
            assertEquals(0, metrics.count(SOURCE_CARDINALITY_PUBLICATIONS));
        }
    }

    @Test void snapshotCloseOwnsActiveCursorsAndConstructionFailureClosesDelegate() {
        var source = new Fixture(); var metrics = new QueryMetrics();
        var snapshot = ObservedTableSnapshot.observe(source);
        var cursor = snapshot.scan(Set.of(), Map.of(), budget(), metrics); cursor.next();
        snapshot.close(); snapshot.close(); assertFalse(cursor.hasNext());
        assertEquals(1, source.cursorCloses); assertEquals(1, source.snapshotCloses);
        assertEquals(1, metrics.count(SOURCE_CARDINALITY_DISCARDS));
        var invalid = new Fixture(); invalid.version = null;
        assertThrows(NullPointerException.class, () -> ObservedTableSnapshot.observe(invalid));
        assertEquals(1, invalid.snapshotCloses);
    }

    private static final class Fixture implements TableSource.Snapshot {
        int rows = 3, scans, cursorCloses, snapshotCloses;
        long estimate = 10_000;
        String version = "snapshot";
        boolean failRead, failClose;
        Runnable afterClose = () -> {};
        public String version() { return version; }
        public TableSource.Consistency consistency() { return TableSource.Consistency.SOURCE_TRANSACTION; }
        public Map<String, TableSource.Type> schema() { return Map.of("id", TableSource.Type.INTEGER); }
        public long estimatedRows() { return estimate; }
        public CloseableIterator<Map<String, GraphValue>> scan(Set<String> columns, Map<String, GraphValue> equalities, QueryBudget budget, QueryMetrics metrics) {
            scans++;
            return new CloseableIterator<>() {
                int read; final int size = equalities.isEmpty() ? rows : 1; boolean closed;
                public boolean hasNext() {
                    if (failRead && read == 1) throw new IllegalStateException("Injected read failure");
                    return !closed && read < size;
                }
                public Map<String, GraphValue> next() { if (!hasNext()) throw new NoSuchElementException(); read++; return Map.of(); }
                public void close() {
                    if (closed) return; closed = true; cursorCloses++; afterClose.run();
                    if (failClose) throw new IllegalStateException("Injected close failure");
                }
            };
        }
        public void close() { snapshotCloses++; }
    }
}
