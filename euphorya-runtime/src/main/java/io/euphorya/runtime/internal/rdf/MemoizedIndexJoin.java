package io.euphorya.runtime.internal.rdf;
import io.euphorya.runtime.internal.support.PullCursor;
import io.euphorya.runtime.internal.support.MemoryAccount;
import io.euphorya.runtime.*;

import io.euphorya.model.*;
import io.euphorya.source.*;
import java.util.*;
import java.util.function.Function;
import static io.euphorya.source.QueryMetrics.Counter.*;

/** Query-local, bounded reuse of completed lookups. The first lookup always streams. */
final class MemoizedIndexJoin extends PullCursor {
    private record Entry(List<QueryRow> rows, long bytes) {}
    private final CloseableIterator<QueryRow> outer;
    private final Function<Map<String,QueryValue>, CloseableIterator<QueryRow>> lookup;
    private final List<String> keys;
    private final QueryBudget budget;
    private final QueryMetrics metrics;
    private final MemoryAccount memory;
    private final long byteLimit;
    private final LinkedHashMap<List<QueryValue>,Entry> cache = new LinkedHashMap<>(16,0.75f,true);
    private CloseableIterator<QueryRow> inner;
    private Iterator<QueryRow> replay = Collections.emptyIterator();
    private QueryRow row;
    private List<QueryValue> pendingKey;
    private List<QueryRow> pending;
    private long bytes, pendingBytes;

    MemoizedIndexJoin(CloseableIterator<QueryRow> outer,
                      Function<Map<String,QueryValue>,CloseableIterator<QueryRow>> lookup,
                      List<String> keys, QueryBudget budget, QueryMetrics metrics, MemoryAccount memory) {
        super(budget);
        this.outer = outer; this.lookup = lookup; this.keys = keys;
        this.budget = budget; this.metrics = metrics; this.memory = memory;
        byteLimit = Math.min(1L << 20, budget.memoryBytes()/8);
    }
    @Override protected QueryRow fetch() {
        while (true) {
            budget.check();
            if (replay.hasNext()) return merge(replay.next());
            if (inner != null) {
                while (inner.hasNext()) {
                    var candidate = inner.next();
                    // Recheck every shared variable, even when a source only pushes down some keys.
                    if (!keys.stream().allMatch(k -> row.values().get(k).equals(candidate.values().get(k)))) continue;
                    if (pending != null) {
                        long charge = pending.size() == 256 ? -1 : retain(candidate);
                        if (charge < 0) bypass();
                        else { pendingBytes += charge; pending.add(candidate); }
                    }
                    return merge(candidate);
                }
                inner.close(); inner = null;
                if (pending != null) {
                    while (cache.size() >= 128) evict();
                    cache.put(pendingKey, new Entry(List.copyOf(pending),pendingBytes));
                    pending = null; pendingKey = null; pendingBytes = 0;
                }
            }
            if (!outer.hasNext()) return null;
            row = outer.next();
            var key = keys.stream().map(k -> row.values().get(k)).toList();
            var entry = cache.get(key);
            if (entry != null) {
                metrics.increment(MEMO_HITS); replay = entry.rows().iterator();
            } else {
                metrics.increment(MEMO_MISSES);
                var bound = new HashMap<String,QueryValue>();
                for (String k : keys) bound.put(k,row.values().get(k));
                long charge = retain(new QueryRow(bound)); // Empty results also retain a charged key.
                if (charge >= 0) { pendingKey = key; pending = new ArrayList<>(); pendingBytes = charge; }
                else metrics.increment(MEMO_BYPASSES);
                inner = lookup.apply(Map.copyOf(bound));
            }
        }
    }
    private QueryRow merge(QueryRow candidate) {
        metrics.increment(JOIN_CANDIDATES);
        var values = new HashMap<>(row.values()); values.putAll(candidate.values()); return new QueryRow(values);
    }
    private long retain(QueryRow value) {
        long charge;
        while ((charge = memory.tryRetain(value,byteLimit-bytes)) < 0 && !cache.isEmpty()) evict();
        if (charge >= 0) bytes += charge;
        return charge;
    }
    private void evict() {
        var entry = cache.pollFirstEntry().getValue();
        memory.release(entry.bytes()); bytes -= entry.bytes(); metrics.increment(MEMO_EVICTIONS);
    }
    private void bypass() {
        memory.release(pendingBytes); bytes -= pendingBytes;
        pending = null; pendingKey = null; pendingBytes = 0; metrics.increment(MEMO_BYPASSES);
    }
    @Override protected void release() {
        try { if (inner != null) inner.close(); }
        finally { try { outer.close(); }
            finally {
                cache.clear(); pending = null; pendingKey = null; row = null; inner = null;
                replay = Collections.emptyIterator(); memory.release(bytes); bytes = 0; pendingBytes = 0;
            }
        }
    }
}
