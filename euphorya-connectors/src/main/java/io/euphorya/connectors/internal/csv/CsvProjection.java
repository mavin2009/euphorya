package io.euphorya.connectors.internal.csv;

import io.euphorya.connectors.internal.shared.TableSnapshotBase;
import io.euphorya.model.GraphValue;
import io.euphorya.source.TableSource;
import org.apache.commons.csv.CSVRecord;
import java.util.*;

/** Cursor-local column access plan. Rejected rows never allocate result maps. */
final class CsvProjection {
    private final String[] names;
    private final int[] ordinals;
    private final TableSource.Type[] types;
    private final GraphValue[] expected, values;
    private final boolean[] projected;

    CsvProjection(Map<String, Integer> header, Map<String, TableSource.Type> schema,
                  Set<String> output, Map<String, GraphValue> bindings) {
        var required = new HashSet<>(output);
        required.addAll(bindings.keySet());
        names = required.toArray(String[]::new);
        ordinals = new int[names.length]; types = new TableSource.Type[names.length];
        expected = new GraphValue[names.length]; values = new GraphValue[names.length];
        projected = new boolean[names.length];
        for (int i = 0; i < names.length; i++) {
            ordinals[i] = Objects.requireNonNull(header.get(names[i]));
            types[i] = schema.get(names[i]); expected[i] = bindings.get(names[i]);
            projected[i] = output.contains(names[i]);
        }
    }

    int width() { return names.length; }

    Map<String, GraphValue> decode(CSVRecord record) {
        boolean matches = true;
        try {
            for (int i = 0; i < names.length; i++) {
                String text = record.get(ordinals[i]);
                var value = TableSnapshotBase.decode(text.equals("\\N") ? null : text, types[i]);
                values[i] = value;
                // Decode every required column, even after rejection: malformed values must still fail.
                if (expected[i] != null && !expected[i].equals(value)) matches = false;
            }
            if (!matches) return null;
            var result = new HashMap<String, GraphValue>();
            for (int i = 0; i < names.length; i++) if (projected[i]) result.put(names[i], values[i]);
            return Map.copyOf(result);
        } finally {
            Arrays.fill(values, null);
        }
    }
}
