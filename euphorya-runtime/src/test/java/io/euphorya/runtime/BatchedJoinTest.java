package io.euphorya.runtime;

import io.euphorya.algebra.QueryLanguage;
import io.euphorya.model.*;
import io.euphorya.planner.*;
import io.euphorya.source.*;
import io.euphorya.source.support.SourceCursor;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.jupiter.api.Assertions.*;
import static io.euphorya.source.QueryMetrics.Counter.*;

class BatchedJoinTest {
    static QueryRow row(String x,String y){return new QueryRow(Map.of("x",new Term.Iri("urn:"+x),"y",new Term.Iri("urn:"+y)));}
    static final QueryRow A=row("a","1"), B=row("a","2");
    static PhysicalPlan.Scan scan(String id) {
        var path=new Relation.AccessPath(id,4,4,512,Map.of("x",1d,"y",2d),Set.of("x"),4,0,2,5);
        return new PhysicalPlan.Scan(new Relation(id,Set.of("x","y"),List.of(path)),path);
    }
    static ScanSource source(List<QueryRow> rows,int failure) {
        return new ScanSource() {
            public Set<String> variables(){return Set.of("x","y");}
            public Set<String> lookupVariables(){return Set.of("x");}
            public Statistics statistics(){return new Statistics(rows.size(),Map.of());}
            public int maxBatchSize(){return 2;}
            public CloseableIterator<QueryRow> open(Map<String,QueryValue> bindings,QueryBudget budget,QueryMetrics metrics) {
                return new SourceCursor<>(budget,metrics) {int i;
                    protected QueryRow fetch(){return i==rows.size()?null:rows.get(i++);}
                    protected void release(){}
                };
            }
            public CloseableIterator<ProbeRow> openBatch(List<Map<String,QueryValue>> probes,QueryBudget budget,QueryMetrics metrics) {
                return new SourceCursor<>(budget,metrics) {int i;
                    protected ProbeRow fetch(){
                        if(i==1&&failure==1)throw new IllegalStateException("Injected partial failure");
                        if(i>=probes.size()*rows.size())return null;
                        int ordinal=probes.size()-1-i/rows.size();var row=rows.get(i++%rows.size());
                        return new ProbeRow(failure==2?99:ordinal,failure==3?new QueryRow(Map.of("x",new GraphValue.Text("bad"))):row);
                    }
                    protected void release(){}
                };
            }
        };
    }
    static QueryExecution execute(int failure,long bytes,AtomicBoolean cancel,List<ResultStage> stages) {
        var executor=new StreamingRdfExecutor(Map.of("l",source(List.of(A,A,B),0),"r",source(List.of(A,A,B),failure)));
        var join=new PhysicalPlan.Join(scan("l"),scan("r"),PhysicalPlan.Algorithm.BATCHED_INDEX_NESTED_LOOP,5,10,Map.of("x",1d,"y",2d));
        return executor.execute(new ExecutionPlan(QueryLanguage.SPARQL_11,"default",join),
                new QueryBudget(bytes,0,Instant.now().plusSeconds(30),cancel::get),stages);
    }
    static void released(QueryExecution execution) {
        assertEquals(0,execution.metrics().retainedBytes());
        assertEquals(execution.metrics().count(CURSORS_OPENED),execution.metrics().count(CURSORS_CLOSED));
    }
    @Test void unorderedCoarseResultsRecheckEverySharedVariableAndPreserveBags() {
        try(var execution=execute(0,1L<<20,new AtomicBoolean(),List.of())) {
            var bag=new HashMap<QueryRow,Integer>();execution.forEachRemaining(r->bag.merge(r,1,Integer::sum));
            assertEquals(Map.of(A,4,B,1),bag);assertEquals(3,execution.metrics().count(BATCH_JOIN_INPUT_ROWS));released(execution);
        }
    }
    @Test void malformedRowsOrdinalsAndPartialFailuresNeverReplayAndRelease() {
        for(int failure:List.of(1,2,3))try(var execution=execute(failure,1L<<20,new AtomicBoolean(),List.of())) {
            assertThrows(IllegalStateException.class,()->execution.forEachRemaining(r->{}));released(execution);
        }
    }
    @Test void cancellationLimitsAndInsufficientMemoryReleaseWindows() {
        var cancel=new AtomicBoolean();
        try(var execution=execute(0,1L<<20,cancel,List.of())) {
            execution.next();cancel.set(true);assertThrows(IllegalStateException.class,execution::hasNext);released(execution);
        }
        for(int limit:List.of(0,1))try(var execution=execute(0,1L<<20,new AtomicBoolean(),List.of(new ResultStage.Slice(0,limit)))) {
            execution.forEachRemaining(r->{});released(execution);
            assertEquals(limit==0?0:2,execution.metrics().count(BATCH_JOIN_INPUT_ROWS));
        }
        try(var execution=execute(0,1,new AtomicBoolean(),List.of())) {
            assertThrows(IllegalStateException.class,execution::hasNext);released(execution);
        }
    }
}
