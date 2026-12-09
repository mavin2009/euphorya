package io.euphorya.connectors;

import io.euphorya.model.GraphValue;
import io.euphorya.source.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static io.euphorya.source.QueryMetrics.Counter.*;

class CsvProjectionTest {
    @TempDir Path directory;
    private QueryBudget budget() { return new QueryBudget(4L << 20, 0, Instant.now().plusSeconds(30), () -> false); }

    @Test void reorderedColumnsCompositeResidualsAndEmptyProjectionPreserveBags() throws Exception {
        var file = directory.resolve("projection.csv");
        Files.writeString(file, "unused,amount,enabled,label\nignored,42,true,\"Éclair\nsecond line\"\nignored,42,true,\"Éclair\nsecond line\"\nignored,42,false,other\nignored,7,true,\\N\n");
        var schema = Map.of("label", TableSource.Type.TEXT, "enabled", TableSource.Type.BOOLEAN,
                "amount", TableSource.Type.INTEGER);
        var connector = new CsvConnector();
        for (var table : List.of(connector.table(file, schema),
                connector.indexedTable(file, schema, Set.of("amount"), 1L << 20))) {
            try (var snapshot = table.open(budget())) {
                var bindings = Map.<String, GraphValue>of("amount", new GraphValue.Integer(42), "enabled", new GraphValue.Bool(true));
                for (var columns : List.of(Set.of("label"), Set.<String>of())) {
                    var metrics = new QueryMetrics();
                    var results = new ArrayList<Map<String, GraphValue>>();
                    try (var rows = snapshot.scan(columns, bindings, budget(), metrics)) { rows.forEachRemaining(results::add); }
                    var expected = columns.isEmpty() ? Map.<String, GraphValue>of() : Map.<String, GraphValue>of("label", new GraphValue.Text("Éclair\nsecond line"));
                    assertEquals(List.of(expected, expected), results);
                    assertEquals(metrics.count(TABLE_ROWS) * (columns.size() + 2), metrics.count(TABLE_VALUES));
                    assertEquals(metrics.count(CURSORS_OPENED), metrics.count(CURSORS_CLOSED));
                    assertThrows(UnsupportedOperationException.class, () -> results.getFirst().put("extra", GraphValue.Null.INSTANCE));
                }
                try (var rows = snapshot.scan(Set.of("amount"), Map.of("label", GraphValue.Null.INSTANCE), budget(), new QueryMetrics())) {
                    assertEquals(Map.of("amount", new GraphValue.Integer(7)), rows.next());
                    assertFalse(rows.hasNext());
                }
            }
        }
    }

    @Test void rejectedRowsStillValidateProjectedValuesAndCloseOnFailure() throws Exception {
        var file = directory.resolve("malformed.csv");
        Files.writeString(file, "key,number\nother,not-a-number\n");
        var table = new CsvConnector().table(file, Map.of("key", TableSource.Type.TEXT, "number", TableSource.Type.INTEGER));
        var metrics = new QueryMetrics();
        try (var snapshot = table.open(budget());
             var rows = snapshot.scan(Set.of("number"), Map.of("key", new GraphValue.Text("wanted")), budget(), metrics)) {
            assertThrows(NumberFormatException.class, rows::hasNext);
            assertFalse(rows.hasNext());
        }
        assertEquals(metrics.count(CURSORS_OPENED), metrics.count(CURSORS_CLOSED));
    }
}
