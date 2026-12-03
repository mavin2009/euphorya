package io.euphorya.connectors.internal.csv;
import io.euphorya.connectors.*;

import io.euphorya.model.GraphValue;
import io.euphorya.source.*;
import org.apache.commons.csv.CSVRecord;
import java.util.*;
import static io.euphorya.source.QueryMetrics.Counter.*;

/** Snapshot-local, demand-driven indexes. One in-flight build; atomic publication only at scan EOF.
 * Memory includes published and in-flight postings. No payload cache or source-file writes.
 */
final class CsvAdaptiveIndexes {
    private final long limit;
    private final Map<String,CsvOffsetIndex> ready=new TreeMap<>();
    private final Set<String> rejected=new HashSet<>();
    private Build pending;
    private long buildRows;
    private long revision;
    long revision() { return revision; }
    private void reject(String column) { if (rejected.add(column)) revision = Math.incrementExact(revision); }
    CsvAdaptiveIndexes(long limit) { if(limit<=0)throw new IllegalArgumentException("Positive index budget required");this.limit=limit; }
    Set<String> eligible(Set<String> columns) {var result=new HashSet<>(columns);result.removeAll(rejected);return Set.copyOf(result);}
    List<Long> candidates(Map<String,GraphValue> bindings) {
        List<Long> best=null;
        for(var index:ready.values()) {
            var candidate=index.candidates(bindings);
            if(candidate!=null&&(best==null||candidate.size()<best.size()))best=candidate;
        }
        return best;
    }
    Build begin(Map<String,GraphValue> bindings,QueryMetrics metrics) {
        if(pending!=null)return null;
        String column=bindings.keySet().stream().filter(c->!ready.containsKey(c)&&!rejected.contains(c)).sorted().findFirst().orElse(null);
        if(column==null)return null;
        long remaining=limit-retained();
        if(remaining<256) {reject(column);metrics.increment(SOURCE_INDEX_FALLBACKS);return null;}
        pending=new Build(column,new CsvOffsetIndex(Set.of(column),remaining),metrics);
        metrics.increment(SOURCE_INDEX_BUILDS);return pending;
    }
    private long retained(){return ready.values().stream().mapToLong(i->i.info().retainedBytes()).sum();}
    TableSource.IndexInfo info() {
        var ndv=new TreeMap<String,Long>();ready.values().forEach(i->ndv.putAll(i.info().distinctValues()));
        long bytes=retained()+(pending==null?0:pending.index.info().retainedBytes());
        var state=!ready.isEmpty()?TableSource.IndexInfo.State.READY:rejected.isEmpty()?TableSource.IndexInfo.State.NONE:TableSource.IndexInfo.State.BUDGET_FALLBACK;
        return new TableSource.IndexInfo(state,buildRows,bytes,ndv);
    }
    void clear(){if(pending!=null)pending.abort();ready.values().forEach(CsvOffsetIndex::clear);ready.clear();}
    final class Build {
        private final String column;
        private final CsvOffsetIndex index;
        private final QueryMetrics metrics;
        private boolean done;
        Build(String column,CsvOffsetIndex index,QueryMetrics metrics){this.column=column;this.index=index;this.metrics=metrics;}
        void add(CSVRecord row,Map<String,TableSource.Type> schema) {
            if(done)return;
            buildRows++;metrics.increment(SOURCE_INDEX_BUILD_ROWS);
            if(!index.add(row,schema)) {
                reject(column);metrics.increment(SOURCE_INDEX_FALLBACKS);abort();
            }
        }
        void publish(){if(done)return;ready.put(column,index);revision = Math.incrementExact(revision);done=true;pending=null;metrics.increment(SOURCE_INDEX_PUBLICATIONS);}
        void abort(){if(done)return;index.clear();done=true;pending=null;metrics.increment(SOURCE_INDEX_ABORTS);}
    }
}
