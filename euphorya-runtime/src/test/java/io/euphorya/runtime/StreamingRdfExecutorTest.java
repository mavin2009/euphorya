package io.euphorya.runtime;

import io.euphorya.algebra.QueryLanguage;
import io.euphorya.model.*;
import io.euphorya.planner.*;
import io.euphorya.source.*;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static io.euphorya.source.QueryMetrics.Counter.*;
import static org.junit.jupiter.api.Assertions.*;

class StreamingRdfExecutorTest {
    private static QueryRow row(String value) { return new QueryRow(Map.of("x",new Term.Iri("urn:"+value))); }
    private static QueryBudget budget(long bytes, AtomicBoolean cancel) { return new QueryBudget(bytes,0,Instant.now().plusSeconds(30),cancel::get); }
    private static ScanSource source(List<QueryRow> rows) {
        return new ScanSource() {
            public Set<String> variables() { return rows.isEmpty()?Set.of("x"):rows.getFirst().values().keySet(); }
            public Set<String> lookupVariables() { return variables(); }
            public Statistics statistics() { return new Statistics(rows.size(),Map.of("x",(double)rows.stream().distinct().count())); }
            public CloseableIterator<QueryRow> open(Map<String,QueryValue> bound, QueryBudget budget, QueryMetrics metrics) {
                metrics.increment(CURSORS_OPENED); metrics.increment(bound.isEmpty()?SCANS:LOOKUPS);
                var iterator=rows.stream().filter(r->bound.entrySet().stream().allMatch(e->e.getValue().equals(r.values().get(e.getKey())))).iterator();
                return new CloseableIterator<>() {
                    private boolean closed;
                    public boolean hasNext() { budget.check(); return !closed&&iterator.hasNext(); }
                    public QueryRow next() { metrics.increment(EXAMINED); return iterator.next(); }
                    public void close() { if(!closed){closed=true;metrics.increment(CURSORS_CLOSED);} }
                };
            }
        };
    }
    private static PhysicalPlan.Scan scan(String id) {
        return new PhysicalPlan.Scan(new Relation(id,Set.of("x"),List.of(new Relation.AccessPath(id,3,3,128,Map.of("x",2d),Set.of("x"),1))),
                new Relation.AccessPath(id,3,3,128,Map.of("x",2d),Set.of("x"),1));
    }
    private static ExecutionPlan plan(PhysicalPlan.Algorithm algorithm) {
        return new ExecutionPlan(QueryLanguage.SPARQL_11,"default",new PhysicalPlan.Join(scan("l"),scan("r"),algorithm,4,10,Map.of("x",1d)));
    }
    private static StreamingRdfExecutor executor() {
        return new StreamingRdfExecutor(Map.of("l",source(List.of(row("a"),row("a"),row("b"))),"r",source(List.of(row("a"),row("a"),row("c")))));
    }
    @Test void allJoinAlgorithmsPreserveBagsAndCloseResources() {
        for(var algorithm:List.of(PhysicalPlan.Algorithm.HASH,PhysicalPlan.Algorithm.NESTED_LOOP,PhysicalPlan.Algorithm.INDEX_NESTED_LOOP,PhysicalPlan.Algorithm.MEMOIZED_INDEX_NESTED_LOOP,PhysicalPlan.Algorithm.BATCHED_INDEX_NESTED_LOOP)) {
            try(var execution=executor().execute(plan(algorithm),budget(1L<<20,new AtomicBoolean()))) {
                var results=new ArrayList<QueryRow>(); execution.forEachRemaining(results::add);
                assertEquals(List.of(row("a"),row("a"),row("a"),row("a")),results);
                assertEquals(execution.metrics().count(CURSORS_OPENED),execution.metrics().count(CURSORS_CLOSED));
                assertEquals(0,execution.metrics().retainedBytes());
            }
        }
    }
    @Test void limitZeroDoesNoIoAndLimitOneReleasesHashTable() {
        for(long limit:new long[]{0,1}) {
            try(var execution=executor().execute(plan(PhysicalPlan.Algorithm.HASH),budget(1L<<20,new AtomicBoolean()),List.of(new ResultStage.Slice(0,limit)))) {
                while(execution.hasNext()) execution.next();
                assertEquals(limit,execution.metrics().count(RESULT_ROWS));
                if(limit==0) assertEquals(0,execution.metrics().count(CURSORS_OPENED));
                assertEquals(0,execution.metrics().retainedBytes());
                assertEquals(execution.metrics().count(CURSORS_OPENED),execution.metrics().count(CURSORS_CLOSED));
            }
        }
    }
    @Test void underestimatedHashBuildFailsBudgetAndClosesRatherThanSilentlySpilling() {
        try(var execution=executor().execute(plan(PhysicalPlan.Algorithm.HASH),budget(1,new AtomicBoolean()))) {
            assertThrows(IllegalStateException.class,execution::hasNext);
            assertEquals(0,execution.metrics().retainedBytes());
            assertEquals(execution.metrics().count(CURSORS_OPENED),execution.metrics().count(CURSORS_CLOSED));
        }
    }
    @Test void cancellationAfterOneResultReleasesRetainedState() {
        var cancelled=new AtomicBoolean();
        try(var execution=executor().execute(plan(PhysicalPlan.Algorithm.HASH),budget(1L<<20,cancelled))) {
            execution.next(); assertTrue(execution.metrics().retainedBytes()>0); cancelled.set(true);
            assertThrows(IllegalStateException.class,execution::hasNext);
            assertEquals(0,execution.metrics().retainedBytes());
            assertEquals(execution.metrics().count(CURSORS_OPENED),execution.metrics().count(CURSORS_CLOSED));
        }
    }
    @Test void distinctProjectionAndOffsetRespectOperatorOrder() {
        try(var execution=executor().execute(plan(PhysicalPlan.Algorithm.HASH),budget(1L<<20,new AtomicBoolean()),
                List.of(new ResultStage.Project(List.of("missing")),new ResultStage.Distinct(),new ResultStage.Slice(0,1)))) {
            assertEquals(new QueryRow(Map.of()),execution.next()); assertFalse(execution.hasNext());
            assertEquals(0,execution.metrics().retainedBytes());
        }
    }
    @Test void memoReusesCompletedAndEmptyLookupsWithoutChangingBags() {
        var executor=new StreamingRdfExecutor(Map.of(
                "l",source(List.of(row("a"),row("a"),row("missing"),row("missing"))),
                "r",source(List.of(row("a"),row("a")))));
        for(int run=0;run<2;run++) try(var execution=executor.execute(plan(PhysicalPlan.Algorithm.MEMOIZED_INDEX_NESTED_LOOP),budget(1L<<20,new AtomicBoolean()))) {
            var result=new ArrayList<QueryRow>(); execution.forEachRemaining(result::add);
            assertEquals(Collections.nCopies(4,row("a")),result);
            assertEquals(2,execution.metrics().count(LOOKUPS));
            assertEquals(2,execution.metrics().count(MEMO_HITS));
            assertEquals(0,execution.metrics().retainedBytes());
            assertEquals(execution.metrics().count(CURSORS_OPENED),execution.metrics().count(CURSORS_CLOSED));
        }
    }
    @Test void memoKeysIncludeEverySharedVariableEvenForSingleKeyAccessPath() {
        var a=new QueryRow(Map.of("x",new Term.Iri("urn:a"),"y",new Term.Iri("urn:1")));
        var b=new QueryRow(Map.of("x",new Term.Iri("urn:a"),"y",new Term.Iri("urn:2")));
        var leftRows=List.of(a,b,a,b);
        var path=new Relation.AccessPath("seek-x",4,4,128,Map.of("x",1d,"y",2d),Set.of("x"),1);
        var left=new PhysicalPlan.Scan(new Relation("l",Set.of("x","y"),List.of(path)),path);
        var right=new PhysicalPlan.Scan(new Relation("r",Set.of("x","y"),List.of(path)),path);
        var root=new PhysicalPlan.Join(left,right,PhysicalPlan.Algorithm.MEMOIZED_INDEX_NESTED_LOOP,4,10,Map.of());
        var executor=new StreamingRdfExecutor(Map.of("l",source(leftRows),"r",source(List.of(a,b))));
        try(var execution=executor.execute(new ExecutionPlan(QueryLanguage.SPARQL_11,"default",root),budget(1L<<20,new AtomicBoolean()))) {
            var result=new ArrayList<QueryRow>(); execution.forEachRemaining(result::add);
            assertEquals(leftRows,result);
            assertEquals(2,execution.metrics().count(LOOKUPS));
            assertEquals(2,execution.metrics().count(MEMO_HITS));
            assertEquals(0,execution.metrics().retainedBytes());
        }
    }
    @Test void memoBypassesOversizedLookupsAndInsufficientBudget() {
        for(long bytes:new long[]{1,1L<<20}) {
            var executor=new StreamingRdfExecutor(Map.of("l",source(List.of(row("a"),row("a"))),
                    "r",source(Collections.nCopies(300,row("a")))));
            try(var execution=executor.execute(plan(PhysicalPlan.Algorithm.MEMOIZED_INDEX_NESTED_LOOP),budget(bytes,new AtomicBoolean()))) {
                var result=new ArrayList<QueryRow>(); execution.forEachRemaining(result::add);
                assertEquals(Collections.nCopies(600,row("a")),result);
                assertEquals(2,execution.metrics().count(LOOKUPS));
                assertEquals(2,execution.metrics().count(MEMO_BYPASSES));
                assertEquals(0,execution.metrics().retainedBytes());
                assertTrue(execution.metrics().peakBytes()<=bytes/8);
            }
        }
    }
    @Test void memoEvictsCompletedEntriesAtKeyAndByteBounds() {
        var rows=new ArrayList<QueryRow>();
        for(int i=0;i<130;i++) rows.add(row("v"+i));
        rows.add(row("v0"));
        for(long bytes:new long[]{8192,1L<<20}) {
            var executor=new StreamingRdfExecutor(Map.of("l",source(rows),"r",source(rows.subList(0,130))));
            try(var execution=executor.execute(plan(PhysicalPlan.Algorithm.MEMOIZED_INDEX_NESTED_LOOP),budget(bytes,new AtomicBoolean()))) {
                var result=new ArrayList<QueryRow>(); execution.forEachRemaining(result::add);
                assertEquals(rows,result);
                assertEquals(131,execution.metrics().count(LOOKUPS));
                assertTrue(execution.metrics().count(MEMO_EVICTIONS)>0);
                assertTrue(execution.metrics().peakBytes()<=bytes/8);
                assertEquals(0,execution.metrics().retainedBytes());
            }
        }
    }
    @Test void memoLimitAndCancellationReleaseIncompleteEntries() {
        for(long limit:new long[]{0,1}) {
            try(var execution=executor().execute(plan(PhysicalPlan.Algorithm.MEMOIZED_INDEX_NESTED_LOOP),
                    budget(1L<<20,new AtomicBoolean()),List.of(new ResultStage.Slice(0,limit)))) {
                execution.forEachRemaining(r->{});
                assertEquals(limit,execution.metrics().count(RESULT_ROWS));
                if(limit==0) assertEquals(0,execution.metrics().count(CURSORS_OPENED));
                assertEquals(0,execution.metrics().retainedBytes());
                assertEquals(execution.metrics().count(CURSORS_OPENED),execution.metrics().count(CURSORS_CLOSED));
            }
        }
        var cancelled=new AtomicBoolean();
        try(var execution=executor().execute(plan(PhysicalPlan.Algorithm.MEMOIZED_INDEX_NESTED_LOOP),budget(1L<<20,cancelled))) {
            execution.next(); assertTrue(execution.metrics().retainedBytes()>0); cancelled.set(true);
            assertThrows(IllegalStateException.class,execution::hasNext);
            assertEquals(0,execution.metrics().retainedBytes());
            assertEquals(execution.metrics().count(CURSORS_OPENED),execution.metrics().count(CURSORS_CLOSED));
        }
    }
    @Test void semiJoinPreservesOuterDuplicatesDropsInnerColumnsAndStopsAtFirstMatch() {
        var innerRows=new ArrayList<QueryRow>();
        for(int i=0;i<100;i++) innerRows.add(new QueryRow(Map.of("x",new Term.Iri("urn:a"),"hidden",new Term.Iri("urn:h"+i))));
        var path=new Relation.AccessPath("r",100,100,256,Map.of("x",1d,"hidden",100d),Set.of("x"),101);
        var right=new PhysicalPlan.Scan(new Relation("r",Set.of("x","hidden"),List.of(path)),path);
        var root=new PhysicalPlan.Join(scan("l"),right,PhysicalPlan.Algorithm.INDEX_SEMI_JOIN,2,10,Map.of("x",1d));
        assertEquals(Set.of("x"),root.variables());
        var executor=new StreamingRdfExecutor(Map.of("l",source(List.of(row("a"),row("a"),row("missing"))),"r",source(innerRows)));
        try(var execution=executor.execute(new ExecutionPlan(QueryLanguage.SPARQL_11,"default",root),budget(1L<<20,new AtomicBoolean()))) {
            var result=new ArrayList<QueryRow>(); execution.forEachRemaining(result::add);
            assertEquals(List.of(row("a"),row("a")),result);
            assertEquals(2,execution.metrics().count(SEMI_MATCHES));
            assertEquals(5,execution.metrics().count(EXAMINED));
            assertEquals(3,execution.metrics().count(LOOKUPS));
            assertEquals(execution.metrics().count(CURSORS_OPENED),execution.metrics().count(CURSORS_CLOSED));
            assertEquals(0,execution.metrics().retainedBytes());
        }
    }
    @Test void semiJoinLimitAndCancellationCloseOwnedCursors() {
        for(long limit:new long[]{0,1}) try(var execution=executor().execute(plan(PhysicalPlan.Algorithm.INDEX_SEMI_JOIN),
                budget(1L<<20,new AtomicBoolean()),List.of(new ResultStage.Slice(0,limit)))) {
            execution.forEachRemaining(r->{});
            assertEquals(limit,execution.metrics().count(RESULT_ROWS));
            if(limit==0) assertEquals(0,execution.metrics().count(CURSORS_OPENED));
            assertEquals(execution.metrics().count(CURSORS_OPENED),execution.metrics().count(CURSORS_CLOSED));
        }
        var cancelled=new AtomicBoolean();
        try(var execution=executor().execute(plan(PhysicalPlan.Algorithm.INDEX_SEMI_JOIN),budget(1L<<20,cancelled))) {
            execution.next(); cancelled.set(true);
            assertThrows(IllegalStateException.class,execution::hasNext);
            assertEquals(execution.metrics().count(CURSORS_OPENED),execution.metrics().count(CURSORS_CLOSED));
        }
    }
    @Test void rejectsCypherBeforeAnyIo() {
        assertThrows(UnsupportedOperationException.class,()->executor().execute(new ExecutionPlan(QueryLanguage.OPENCYPHER_9,"g",scan("l")),budget(1024,new AtomicBoolean())));
    }

    private static ExecutionPlan optionalPlan(boolean indexed) {
        return new ExecutionPlan(QueryLanguage.SPARQL_11,"default",
                new PhysicalPlan.CompatibilityJoin(scan("l"),scan("r"),true,indexed,5,10));
    }
    @Test void optionalPreservesMatchedDuplicatesAndEmitsUnmatchedOnce() {
        for (boolean indexed:new boolean[]{false,true})
            try (var execution=executor().execute(optionalPlan(indexed),budget(1L<<20,new AtomicBoolean()))) {
                var rows=new ArrayList<QueryRow>(); execution.forEachRemaining(rows::add);
                assertEquals(List.of(row("a"),row("a"),row("a"),row("a"),row("b")),rows);
                assertEquals(0,execution.metrics().retainedBytes());
                assertEquals(execution.metrics().count(CURSORS_OPENED),execution.metrics().count(CURSORS_CLOSED));
            }
    }
    @Test void optionalLimitsCancellationAndBudgetFailureCloseAllState() {
        for (boolean indexed:new boolean[]{false,true}) {
            for (long limit:new long[]{0,1})
                try(var execution=executor().execute(optionalPlan(indexed),budget(1L<<20,new AtomicBoolean()),List.of(new ResultStage.Slice(0,limit)))) {
                    execution.forEachRemaining(r->{});
                    assertEquals(limit,execution.metrics().count(RESULT_ROWS));
                    if(limit==0) assertEquals(0,execution.metrics().count(CURSORS_OPENED));
                    assertEquals(0,execution.metrics().retainedBytes());
                    assertEquals(execution.metrics().count(CURSORS_OPENED),execution.metrics().count(CURSORS_CLOSED));
                }
            var cancelled=new AtomicBoolean();
            try(var execution=executor().execute(optionalPlan(indexed),budget(1L<<20,cancelled))) {
                execution.next(); assertTrue(execution.metrics().retainedBytes()>0); cancelled.set(true);
                assertThrows(IllegalStateException.class,execution::hasNext);
                assertEquals(0,execution.metrics().retainedBytes());
                assertEquals(execution.metrics().count(CURSORS_OPENED),execution.metrics().count(CURSORS_CLOSED));
            }
            try(var execution=executor().execute(optionalPlan(indexed),budget(1,new AtomicBoolean()))) {
                assertThrows(IllegalStateException.class,execution::hasNext);
                assertEquals(0,execution.metrics().retainedBytes());
                assertEquals(execution.metrics().count(CURSORS_OPENED),execution.metrics().count(CURSORS_CLOSED));
            }
        }
    }
    @Test void nullableBindingsMatchAnyTermAndCannotEnterFullyBoundOperators() {
        var nullable=new PhysicalPlan.CompatibilityJoin(new PhysicalPlan.Unit(),scan("l"),true,false,1,1);
        var executor=new StreamingRdfExecutor(Map.of("l",source(List.of()),"r",source(List.of(row("a"),row("b")))));
        var joined=new PhysicalPlan.CompatibilityJoin(nullable,scan("r"),false,false,2,2);
        assertTrue(nullable.definitelyBoundVariables().isEmpty());
        assertEquals(Set.of("x"),joined.definitelyBoundVariables());
        try(var execution=executor.execute(new ExecutionPlan(QueryLanguage.SPARQL_11,"default",joined),budget(1L<<20,new AtomicBoolean()))) {
            var rows=new ArrayList<QueryRow>(); execution.forEachRemaining(rows::add);
            assertEquals(List.of(row("a"),row("b")),rows); assertEquals(0,execution.metrics().retainedBytes());
        }
        var invalid=new PhysicalPlan.Join(nullable,scan("r"),PhysicalPlan.Algorithm.HASH,2,2,Map.of());
        assertThrows(IllegalArgumentException.class,()->executor.execute(new ExecutionPlan(QueryLanguage.SPARQL_11,"default",invalid),budget(1L<<20,new AtomicBoolean())));
        var invalidIndex=new PhysicalPlan.CompatibilityJoin(nullable,scan("r"),true,true,2,2);
        assertThrows(IllegalArgumentException.class,()->executor.execute(new ExecutionPlan(QueryLanguage.SPARQL_11,"default",invalidIndex),budget(1L<<20,new AtomicBoolean())));
    }
    @Test void optionalRightOpenFailureReleasesOuter() {
        ScanSource broken=new ScanSource() {
            public Set<String> variables(){return Set.of("x");}
            public Set<String> lookupVariables(){return Set.of();}
            public Statistics statistics(){return new Statistics(1,Map.of("x",1d));}
            public CloseableIterator<QueryRow> open(Map<String,QueryValue> bound,QueryBudget budget,QueryMetrics metrics){throw new IllegalStateException("source unavailable");}
        };
        var executor=new StreamingRdfExecutor(Map.of("l",source(List.of(row("a"))),"r",broken));
        try(var execution=executor.execute(optionalPlan(false),budget(1L<<20,new AtomicBoolean()))) {
            assertEquals("source unavailable",assertThrows(IllegalStateException.class,execution::hasNext).getMessage());
            assertEquals(0,execution.metrics().retainedBytes());
            assertEquals(execution.metrics().count(CURSORS_OPENED),execution.metrics().count(CURSORS_CLOSED));
        }
    }

    @Test void minusPreservesSurvivorBagsAndClosesAtLimits() {
        var minus=new ExecutionPlan(QueryLanguage.SPARQL_11,"default",new PhysicalPlan.Minus(scan("l"),scan("r")));
        for(long limit:List.of(0L,1L,10L)) {
            try(var execution=executor().execute(minus,budget(1L<<20,new AtomicBoolean()),List.of(new ResultStage.Slice(0,limit)))) {
                var rows=new ArrayList<QueryRow>();execution.forEachRemaining(rows::add);
                assertEquals(limit==0?List.of():List.of(row("b")),rows);
                assertEquals(0,execution.metrics().retainedBytes());
                assertEquals(execution.metrics().count(CURSORS_OPENED),execution.metrics().count(CURSORS_CLOSED));
                if(limit==0)assertEquals(0,execution.metrics().count(CURSORS_OPENED));
            }
        }
    }
    @Test void minusMemoryFailureAndCancellationReleaseBothInputs() {
        var minus=new ExecutionPlan(QueryLanguage.SPARQL_11,"default",new PhysicalPlan.Minus(scan("l"),scan("r")));
        try(var execution=executor().execute(minus,budget(1,new AtomicBoolean()))) {
            assertThrows(IllegalStateException.class,execution::hasNext);
            assertEquals(0,execution.metrics().retainedBytes());
            assertEquals(execution.metrics().count(CURSORS_OPENED),execution.metrics().count(CURSORS_CLOSED));
        }
        var cancelled=new AtomicBoolean();
        try(var execution=executor().execute(minus,budget(1L<<20,cancelled))) {
            execution.next();cancelled.set(true);
            assertThrows(IllegalStateException.class,execution::hasNext);
            assertEquals(0,execution.metrics().retainedBytes());
            assertEquals(execution.metrics().count(CURSORS_OPENED),execution.metrics().count(CURSORS_CLOSED));
        }
    }
}
