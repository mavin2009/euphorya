package io.euphorya.source.support;

import io.euphorya.source.*;
import io.euphorya.model.*;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static io.euphorya.source.QueryMetrics.Counter.*;

class FilteredScanSourceTest {
    private static Term.Iri iri(String id){return new Term.Iri("urn:"+id);}
    private static QueryBudget budget(){return new QueryBudget(1L<<20,0,Instant.now().plusSeconds(30),()->false);}
    private static final class Input implements ScanSource {
        int batchCalls,scanCalls;
        final List<QueryRow> rows=List.of(new QueryRow(Map.of("id",iri("1"),"v",iri("keep"))),
                new QueryRow(Map.of("id",iri("1"),"v",iri("drop"))),new QueryRow(Map.of("id",iri("2"),"v",iri("keep"))));
        public Set<String> variables(){return Set.of("id","v");}
        public Set<String> lookupVariables(){return variables();}
        public Statistics statistics(){return new Statistics(3,Map.of("id",2d,"v",2d));}
        public int maxBatchSize(){return 64;}
        public CloseableIterator<QueryRow> open(Map<String,QueryValue> bound,QueryBudget budget,QueryMetrics metrics){
            scanCalls++;var iterator=rows.iterator();
            return new SourceCursor<>(budget,metrics){
                protected QueryRow fetch(){while(iterator.hasNext()){var row=iterator.next();if(bound.entrySet().stream().allMatch(e->e.getValue().equals(row.values().get(e.getKey()))))return row;}return null;}
                protected void release(){}
            };
        }
        public CloseableIterator<ProbeRow> openBatch(List<Map<String,QueryValue>> probes,QueryBudget budget,QueryMetrics metrics){
            batchCalls++;return ScanSource.super.openBatch(probes,budget,metrics);
        }
    }
    @Test void residualKeepsBatchCapabilityAndDuplicateProbeOrdinals(){
        var input=new Input();var filtered=new FilteredScanSource(input,Map.of("id",iri("1")),row->iri("keep").equals(row.values().get("v")));
        assertEquals(64,filtered.maxBatchSize());var metrics=new QueryMetrics();
        try(var cursor=filtered.openBatch(List.of(Map.of("v",iri("keep")),Map.of("v",iri("keep"))),budget(),metrics)){
            var rows=new ArrayList<ScanSource.ProbeRow>();cursor.forEachRemaining(rows::add);
            assertEquals(List.of(0,1),rows.stream().map(ScanSource.ProbeRow::requestIndex).toList());
            assertTrue(rows.stream().allMatch(row->row.row().equals(input.rows.getFirst())));
        }
        assertEquals(1,input.batchCalls);assertEquals(0,metrics.retainedBytes());assertEquals(metrics.count(CURSORS_OPENED),metrics.count(CURSORS_CLOSED));
    }
    @Test void conflictingFixedBindingsAreEmptyWithoutRenumberingOtherProbes(){
        var input=new Input();var filtered=new FilteredScanSource(input,Map.of("id",iri("1")),row->iri("keep").equals(row.values().get("v")));
        var metrics=new QueryMetrics();
        try(var cursor=filtered.openBatch(List.of(Map.of("id",iri("1")),Map.of("id",iri("2")),Map.of("id",iri("1"))),budget(),metrics)){
            var rows=new ArrayList<ScanSource.ProbeRow>();cursor.forEachRemaining(rows::add);
            assertEquals(List.of(0,2),rows.stream().map(ScanSource.ProbeRow::requestIndex).toList());
        }
        assertEquals(0,input.batchCalls);assertEquals(2,input.scanCalls);
        assertEquals(0,metrics.retainedBytes());assertEquals(metrics.count(CURSORS_OPENED),metrics.count(CURSORS_CLOSED));
    }
    @Test void failedPredicateClosesBatchAndReleasesProbeMemory(){
        var input=new Input();var filtered=new FilteredScanSource(input,Map.of(),row->{throw new IllegalStateException("Resource failure");});
        var metrics=new QueryMetrics();
        try(var cursor=filtered.openBatch(List.of(Map.of("id",iri("1"))),budget(),metrics)){
            assertThrows(IllegalStateException.class,cursor::hasNext);
            assertEquals(0,metrics.retainedBytes());assertEquals(metrics.count(CURSORS_OPENED),metrics.count(CURSORS_CLOSED));
        }
    }
}
