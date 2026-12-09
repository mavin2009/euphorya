package io.euphorya.source;

import org.junit.jupiter.api.Test;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class QueryMetricsTest {
    @Test void snapshotsAreSparseImmutableAndIndependent() {
        var metrics = new QueryMetrics();
        assertEquals(Map.of(), metrics.counters());
        assertEquals(0, metrics.count(null));
        for (var counter : QueryMetrics.Counter.values()) assertEquals(0, metrics.count(counter));
        metrics.add(QueryMetrics.Counter.TABLE_ROWS, 0);
        var before = metrics.counters();
        assertEquals(Map.of(QueryMetrics.Counter.TABLE_ROWS, 0L), before);
        assertThrows(UnsupportedOperationException.class, () -> before.clear());
        for (var counter : QueryMetrics.Counter.values()) {
            metrics.add(counter, 1000);
            metrics.increment(counter);
            assertEquals(1001, metrics.count(counter));
        }
        assertEquals(0L, before.get(QueryMetrics.Counter.TABLE_ROWS));
        assertEquals(QueryMetrics.Counter.values().length, metrics.counters().size());
        assertThrows(IllegalArgumentException.class, () -> metrics.add(QueryMetrics.Counter.TABLE_ROWS, -1));
        assertEquals(1001, metrics.count(QueryMetrics.Counter.TABLE_ROWS));
    }
}
