package io.euphorya.source;

import io.euphorya.model.*;
import io.euphorya.source.support.SourceCursor;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.jupiter.api.Assertions.*;

class ScanBatchTest {
    static final Term.Iri A=new Term.Iri("urn:a"),B=new Term.Iri("urn:b");
    static QueryBudget budget(long bytes,AtomicBoolean cancel){return new QueryBudget(bytes,0,Instant.now().plusSeconds(30),cancel::get);}
    static ScanSource source(){
        return new ScanSource(){
            public Set<String> variables(){return Set.of("x","y");}
            public Set<String> lookupVariables(){return Set.of("x");}
            public Statistics statistics(){return new Statistics(3,Map.of());}
            public CloseableIterator<QueryRow> open(Map<String,QueryValue> bindings,QueryBudget budget,QueryMetrics metrics){
                return new SourceCursor<>(budget,metrics){int i;
                    protected QueryRow fetch(){return i++<3?new QueryRow(Map.of("x",i==3?B:A,"y",B)):null;}
                    protected void release(){}
                };
            }
        };
    }
    @Test void fallbackRechecksEqualityAndProjectionPreservesDuplicateRequestOrdinals(){
        var metrics=new QueryMetrics();var results=new ArrayList<ScanSource.ProbeRow>();
        try(var cursor=source().project(Set.of("x")).openBatch(List.of(Map.of("x",A),Map.of("x",A)),budget(1L<<20,new AtomicBoolean()),metrics)){
            cursor.forEachRemaining(results::add);
        }
        assertEquals(List.of(0,0,1,1),results.stream().map(ScanSource.ProbeRow::requestIndex).toList());
        assertTrue(results.stream().allMatch(r->r.row().values().equals(Map.of("x",A))));
        assertEquals(0,metrics.retainedBytes());
        assertEquals(metrics.count(QueryMetrics.Counter.CURSORS_OPENED),metrics.count(QueryMetrics.Counter.CURSORS_CLOSED));
    }
    @Test void invalidMetadataAndCancellationReleaseAccounting(){
        var metrics=new QueryMetrics();var cancel=new AtomicBoolean();var budget=budget(1L<<20,cancel);
        assertThrows(IllegalArgumentException.class,()->source().openBatch(Collections.nCopies(65,Map.of("x",A)),budget,metrics));
        assertThrows(IllegalArgumentException.class,()->source().openBatch(List.of(Map.of()),budget,metrics));
        assertThrows(IllegalStateException.class,()->source().openBatch(List.of(Map.of("x",A)),budget(1,new AtomicBoolean()),metrics));
        try(var cursor=source().openBatch(List.of(Map.of("x",A)),budget,metrics)){
            cursor.next();cancel.set(true);assertThrows(IllegalStateException.class,cursor::hasNext);
        }
        assertEquals(0,metrics.retainedBytes());
        assertEquals(metrics.count(QueryMetrics.Counter.CURSORS_OPENED),metrics.count(QueryMetrics.Counter.CURSORS_CLOSED));
    }
    @Test void emptyAndEarlyClosedBatchesReleaseMetadata(){
        var metrics=new QueryMetrics();
        for(var probes:List.<List<Map<String,QueryValue>>>of(List.of(),List.of(Map.of("x",A)))){
            try(var cursor=source().openBatch(probes,budget(1L<<20,new AtomicBoolean()),metrics)){
                assertEquals(!probes.isEmpty(),cursor.hasNext());
            }
            assertEquals(0,metrics.retainedBytes());
        }
    }
}
