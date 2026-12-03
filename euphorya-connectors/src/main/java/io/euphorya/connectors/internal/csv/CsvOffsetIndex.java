package io.euphorya.connectors.internal.csv;
import io.euphorya.connectors.internal.shared.TableSnapshotBase;
import io.euphorya.connectors.*;

import io.euphorya.model.GraphValue;
import io.euphorya.source.*;
import org.apache.commons.csv.CSVRecord;
import java.util.*;

/** Keys and original-file byte offsets only. No payload rows, triples or graph entities. */
final class CsvOffsetIndex {
    private final Map<String, Map<GraphValue, List<Long>>> postings = new TreeMap<>();
    private final long limit;
    private long bytes, rows;
    private boolean fallback;

    CsvOffsetIndex(Set<String> columns, long limit) {
        if (limit <= 0) throw new IllegalArgumentException("Positive source index budget required");
        this.limit = limit;
        bytes = 128L + 128L * columns.size();
        if (bytes > limit) { fallback = true; bytes = 0; }
        else columns.forEach(c -> postings.put(c, new HashMap<>()));
    }
    boolean add(CSVRecord record, Map<String, TableSource.Type> schema) {
        if (fallback) return false;
        rows++;
        for (var entry : postings.entrySet()) {
            String text = record.get(entry.getKey());
            var key = TableSnapshotBase.decode(text.equals("\\N") ? null : text, schema.get(entry.getKey()));
            var offsets = entry.getValue().get(key);
            long charge = 40 + (offsets == null ? 192L + (key instanceof GraphValue.Text t ? 2L * t.value().length() : 32) : 0);
            if (charge > limit - bytes) {
                postings.clear(); bytes = 0; fallback = true; return false;
            }
            bytes += charge;
            if (offsets == null) { offsets = new ArrayList<>(); entry.getValue().put(key, offsets); }
            offsets.add(record.getBytePosition());
        }
        return true;
    }
    /** null means no index; an empty list proves no candidates. Smallest posting wins. */
    List<Long> candidates(Map<String, GraphValue> bindings) {
        List<Long> best = null;
        for (var entry : bindings.entrySet()) {
            var values = postings.get(entry.getKey());
            if (values == null) continue;
            var candidate = values.getOrDefault(entry.getValue(), List.of());
            if (best == null || candidate.size() < best.size()) best = candidate;
        }
        return best;
    }
    TableSource.IndexInfo info() {
        var ndv = new TreeMap<String, Long>();
        postings.forEach((column, values) -> ndv.put(column, (long)values.size()));
        return new TableSource.IndexInfo(fallback ? TableSource.IndexInfo.State.BUDGET_FALLBACK : TableSource.IndexInfo.State.READY,
                rows, bytes, ndv);
    }
    void clear() { postings.clear(); bytes = 0; }
}
