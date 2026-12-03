package io.euphorya.engine;

import io.euphorya.algebra.*;
import io.euphorya.model.*;
import io.euphorya.source.*;
import io.euphorya.rdf.memory.MemoryRdfDataset;
import io.euphorya.graph.memory.MemoryPropertyGraph;
import org.junit.jupiter.api.Test;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static io.euphorya.source.QueryMetrics.Counter.*;
import static org.junit.jupiter.api.Assertions.*;

class MaterializationTest {
    private static final QueryRequest ALL=QueryRequest.sparql("SELECT ?s ?v WHERE {?s <urn:p> ?v}","urn:");
    private static QueryBudget budget(){return new QueryBudget(16L<<20,0,Instant.now().plusSeconds(30),()->false);}
    private static Term.Iri iri(String value){return new Term.Iri(value);}
    private static MemoryRdfDataset data(int size){var rows=new ArrayList<Quad>();for(int i=0;i<size;i++)rows.add(Quad.triple(iri("urn:s"+i),iri("urn:p"),iri("urn:v"+(i%2))));return new MemoryRdfDataset("default",rows);}
    private static MaterializationPolicy policy(long bytes,int entries,int rows,int indexes){return new MaterializationPolicy(bytes,bytes,entries,rows,indexes,bytes/2,2,4,Duration.ofMinutes(1));}
    private static List<QueryRow> read(MaterializedResult result,Map<String,QueryValue> bindings){try(var rows=result.lookup(bindings,budget())){var list=new ArrayList<QueryRow>();rows.forEachRemaining(list::add);return list;}}
    private static class Source implements RdfDataset {
        volatile MemoryRdfDataset data;final AtomicInteger opens=new AtomicInteger(),closes=new AtomicInteger();
        volatile boolean fail,closed;volatile CountDownLatch entered,release;
        Source(int size){data=data(size);}
        public String name(){return "default";}public String version(){return data.version();}
        public Optional<DataVersion> dataVersion(List<LogicalPlan.Match> patterns){if(closed)throw new IllegalStateException("Closed snapshot");return data.dataVersion(patterns);}
        public ScanSource source(LogicalPlan.Match pattern){var scan=data.source(pattern);return new ScanSource(){
            public Set<String> variables(){return scan.variables();}public Set<String> lookupVariables(){return scan.lookupVariables();}public Statistics statistics(){return scan.statistics();}
            public CloseableIterator<QueryRow> open(Map<String,QueryValue> bindings,QueryBudget budget,QueryMetrics metrics){
                opens.incrementAndGet();if(entered!=null){entered.countDown();try{if(!release.await(10,TimeUnit.SECONDS))throw new IllegalStateException("Timed out");}catch(InterruptedException e){Thread.currentThread().interrupt();throw new IllegalStateException(e);}}
                var cursor=scan.open(bindings,budget,metrics);return new CloseableIterator<>(){int count;boolean done;
                    public boolean hasNext(){if(fail&&count==2)throw new IllegalStateException("Injected source failure");return cursor.hasNext();}
                    public QueryRow next(){count++;return cursor.next();}public void close(){if(!done){done=true;closes.incrementAndGet();cursor.close();}}
                };
            }
        };}
    }
    @Test void reusesCompleteResultsAndBuildsOneLazyIndexForRepeatedLookups() {
        var source=new Source(1000);var engine=new EuphoryaEngine(source);
        try(var cache=new MaterializedQueryCache();var result=engine.materialize(ALL,cache,budget())) {
            assertEquals(1000,result.rowCount());assertTrue(result.indexedVariables().isEmpty());int scans=source.opens.get();
            for(int i=0;i<1000;i++)try(var rows=result.lookup(Map.of("s",iri("urn:s"+(i%1000))),budget())) {
                assertEquals(iri("urn:s"+i),rows.next().get("s").orElseThrow());assertFalse(rows.hasNext());assertEquals(1,rows.metrics().count(EXAMINED));
            }
            try(var reused=engine.materialize(ALL,cache,budget())) {assertEquals(1000,reused.rowCount());assertEquals(scans,source.opens.get());}
            assertEquals(1,cache.stats().builds());assertEquals(1,cache.stats().hits());assertEquals(1,cache.stats().indexBuilds());
            assertEquals(1000,cache.stats().examinedRows());assertTrue(cache.stats().retainedBytes()<=MaterializationPolicy.defaults().maxBytes());
            assertEquals(source.opens.get(),source.closes.get());
            System.out.printf("materialized rows=1000 repeated_lookups=1000 source_scans=%d builds=%d index_builds=%d examined=%d retained_bytes=%d%n",scans,cache.stats().builds(),cache.stats().indexBuilds(),cache.stats().examinedRows(),cache.stats().retainedBytes());
        }
    }
    @Test void preservesBagsUnboundEmptyHeadersAndPostSliceLookupSemantics() {
        var engine=new EuphoryaEngine(data(6));
        try(var cache=new MaterializedQueryCache()) {
            var bag=QueryRequest.sparql("SELECT ?v ?missing WHERE {?s <urn:p> ?v OPTIONAL {?s <urn:none> ?missing}}","urn:");
            try(var result=engine.materialize(bag,cache,budget())) {
                assertEquals(6,read(result,Map.of()).size());assertEquals(3,read(result,Map.of("v",iri("urn:v0"))).size());
                assertTrue(read(result,Map.of("missing",GraphValue.Null.INSTANCE)).isEmpty());
                assertThrows(IllegalArgumentException.class,()->read(result,Map.of("typo",iri("urn:x"))));
            }
            try(var empty=engine.materialize(QueryRequest.sparql("SELECT ?s WHERE {?s <urn:none> ?o}","urn:"),cache,budget())) {
                assertEquals(Set.of("s"),empty.variables());assertTrue(read(empty,Map.of("s",iri("urn:s1"))).isEmpty());
            }
            try(var limited=engine.materialize(QueryRequest.sparql(ALL.text()+" LIMIT 1", "urn:"),cache,budget())) {
                var row=read(limited,Map.of()).getFirst();assertEquals(List.of(row),read(limited,row.values()));
                assertEquals(1,limited.rowCount());assertTrue(read(limited,Map.of("s",iri("urn:absent"))).isEmpty());
            }
        }
    }
    @Test void cypherNullAndRdfTermsRemainDistinct() {
        var nodes=List.of(new PropertyGraphSource.Node(new GraphValue.EntityId("default","1"),Set.of("Person"),Map.of("name",new GraphValue.Text("Ada"))),
                new PropertyGraphSource.Node(new GraphValue.EntityId("default","2"),Set.of("Person"),Map.of()));
        var engine=new EuphoryaEngine(data(2),new MemoryPropertyGraph("default",nodes,List.of()));
        try(var cache=new MaterializedQueryCache();var result=engine.materialize(QueryRequest.cypher("MATCH (p:Person) RETURN p.name AS name","default"),cache,budget())) {
            assertEquals(2,result.rowCount());assertEquals(1,read(result,Map.of("name",GraphValue.Null.INSTANCE)).size());
            assertEquals(1,read(result,Map.of("name",new GraphValue.Text("Ada"))).size());
            assertTrue(read(result,Map.of("name",new Term.Literal("Ada",iri("http://www.w3.org/2001/XMLSchema#string"),Optional.empty()))).isEmpty());
        }
    }
    @Test void changedOrClosedSourcesNeverServeStaleMaterializedResults() {
        var source=new Source(2);var engine=new EuphoryaEngine(source);
        try(var cache=new MaterializedQueryCache();var old=engine.materialize(ALL,cache,budget())) {
            source.data=data(3);assertThrows(IllegalStateException.class,()->read(old,Map.of()));
            try(var updated=engine.materialize(ALL,cache,budget())){assertEquals(3,updated.rowCount());}
            assertEquals(2,cache.stats().builds());source.closed=true;
            assertThrows(IllegalStateException.class,()->engine.materialize(ALL,cache,budget()));
        }
    }
    @Test void clearKeepsPinnedRowsChargedAndClosingLeaseClosesItsCursors() {
        var engine=new EuphoryaEngine(data(10));
        try(var cache=new MaterializedQueryCache(policy(32768,1,100,0))) {
            var result=engine.materialize(ALL,cache,budget());var cursor=result.lookup(Map.of(),budget());assertTrue(cursor.hasNext());
            long retained=cache.stats().retainedBytes();cache.clear();assertEquals(0,cache.stats().entries());assertEquals(retained,cache.stats().retainedBytes());
            assertThrows(MaterializationCapacityException.class,()->engine.materialize(ALL,cache,budget()));
            assertEquals(10,result.rowCount());result.close();assertFalse(cursor.hasNext());assertEquals(0,cache.stats().retainedBytes());assertEquals(0,cache.stats().pins());
            try(var retry=engine.materialize(ALL,cache,budget())){assertEquals(10,retry.rowCount());}
            assertEquals(0,cache.stats().reservedBytes());
        }
    }
    @Test void oversizedAndFailedBuildsPublishNothingAndReleaseTheirReservation() {
        var source=new Source(10);var engine=new EuphoryaEngine(source);
        try(var cache=new MaterializedQueryCache(policy(4096,2,3,0))) {
            assertThrows(MaterializationCapacityException.class,()->engine.materialize(ALL,cache,budget()));
            assertEquals(0,cache.stats().entries());assertEquals(0,cache.stats().reservedBytes());assertEquals(0,cache.stats().retainedBytes());
        }
        source.fail=true;
        try(var cache=new MaterializedQueryCache()) {
            assertThrows(IllegalStateException.class,()->engine.materialize(ALL,cache,budget()));
            assertEquals(0,cache.stats().entries());assertEquals(0,cache.stats().reservedBytes());source.fail=false;
            try(var retry=engine.materialize(ALL,cache,budget())){assertEquals(10,retry.rowCount());}
        }
        assertEquals(source.opens.get(),source.closes.get());
    }
    @Test void indexBudgetFallbackAndCancelledIndexBuildRemainExact() {
        var engine=new EuphoryaEngine(data(100));
        try(var cache=new MaterializedQueryCache(policy(1<<20,2,1000,0));var result=engine.materialize(ALL,cache,budget())) {
            try(var rows=result.lookup(Map.of("s",iri("urn:s9")),budget())){assertEquals(1,readAll(rows).size());assertEquals(100,rows.metrics().count(EXAMINED));}
            assertEquals(0,cache.stats().indexBuilds());assertEquals(1,cache.stats().indexFallbacks());
        }
        try(var cache=new MaterializedQueryCache();var result=engine.materialize(ALL,cache,budget())) {
            long retained=cache.stats().retainedBytes();var checks=new AtomicInteger();var cancelled=new QueryBudget(1<<20,0,Instant.now().plusSeconds(30),()->checks.incrementAndGet()>10);
            assertThrows(IllegalStateException.class,()->result.lookup(Map.of("s",iri("urn:s9")),cancelled));
            assertEquals(retained,cache.stats().retainedBytes());assertTrue(result.indexedVariables().isEmpty());assertEquals(1,read(result,Map.of("s",iri("urn:s9"))).size());
        }
    }
    private static List<QueryRow> readAll(io.euphorya.runtime.QueryExecution rows){var result=new ArrayList<QueryRow>();rows.forEachRemaining(result::add);return result;}
    @Test void concurrentIdenticalMissesShareOneBuild() throws Exception {
        var source=new Source(20);source.entered=new CountDownLatch(1);source.release=new CountDownLatch(1);var engine=new EuphoryaEngine(source);
        try(var cache=new MaterializedQueryCache();var executor=Executors.newFixedThreadPool(2)) {
            var first=executor.submit(()->engine.materialize(ALL,cache,budget()));assertTrue(source.entered.await(5,TimeUnit.SECONDS));
            var second=executor.submit(()->engine.materialize(ALL,cache,budget()));
            try {long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);while(cache.stats().waiting()==0&&System.nanoTime()<until)Thread.sleep(5);assertEquals(1,cache.stats().waiting());}
            finally{source.release.countDown();}
            try(var a=first.get(5,TimeUnit.SECONDS);var b=second.get(5,TimeUnit.SECONDS)){assertEquals(20,a.rowCount());assertEquals(20,b.rowCount());}
            assertEquals(1,cache.stats().builds());assertEquals(1,source.opens.get());assertEquals(0,cache.stats().waiting());
        }
    }
    @Test void clearDuringBuildPreventsLatePublication() throws Exception {
        var source=new Source(10);source.entered=new CountDownLatch(1);source.release=new CountDownLatch(1);var engine=new EuphoryaEngine(source);
        try(var cache=new MaterializedQueryCache();var executor=Executors.newSingleThreadExecutor()) {
            var build=executor.submit(()->engine.materialize(ALL,cache,budget()));
            try{assertTrue(source.entered.await(5,TimeUnit.SECONDS));cache.clear();}finally{source.release.countDown();}
            assertThrows(ExecutionException.class,()->build.get(5,TimeUnit.SECONDS));assertEquals(0,cache.stats().entries());assertEquals(0,cache.stats().reservedBytes());assertEquals(0,cache.stats().activeBuilds());
        }
    }
    @Test void retentionExpiryAndLruEvictionAreBounded() {
        var engine=new EuphoryaEngine(data(5));
        var limits=new MaterializationPolicy(65536,16384,2,100,1,4096,1,0,Duration.ofMinutes(1));
        try(var cache=new MaterializedQueryCache(limits)) {
            var one=QueryRequest.sparql(ALL.text()+" LIMIT 1","urn:");var two=QueryRequest.sparql(ALL.text()+" LIMIT 2","urn:");var three=QueryRequest.sparql(ALL.text()+" LIMIT 3","urn:");
            try(var a=engine.materialize(one,cache,budget())){assertEquals(1,a.rowCount());}
            try(var b=engine.materialize(two,cache,budget())){assertEquals(2,b.rowCount());}
            try(var hit=engine.materialize(one,cache,budget())){assertEquals(1,hit.rowCount());}
            try(var c=engine.materialize(three,cache,budget())){assertEquals(3,c.rowCount());}
            assertEquals(3,cache.stats().builds());assertEquals(2,cache.stats().entries());assertEquals(1,cache.stats().evictions());
            try(var missed=engine.materialize(two,cache,budget())){assertEquals(2,missed.rowCount());}
            assertEquals(4,cache.stats().builds());assertTrue(cache.stats().peakBytes()<=limits.maxBytes());
        }
        var expiry=new MaterializationPolicy(65536,16384,2,100,1,4096,1,0,Duration.ofNanos(1));
        try(var cache=new MaterializedQueryCache(expiry)) {
            try(var a=engine.materialize(ALL,cache,budget())){assertEquals(5,a.rowCount());}
            try(var b=engine.materialize(ALL,cache,budget())){assertEquals(5,b.rowCount());}
            assertEquals(2,cache.stats().builds());assertEquals(1,cache.stats().entries());
        }
    }
    @Test void unverifiableSourcesDeclineCachingWithoutBreakingOrdinaryQueries() {
        var memory=data(2);var source=new RdfDataset(){
            public String name(){return memory.name();}public String version(){return memory.version();}
            public ScanSource source(LogicalPlan.Match pattern){return memory.source(pattern);}
        };
        var engine=new EuphoryaEngine(source);
        try(var cache=new MaterializedQueryCache()) {
            assertThrows(UnsupportedOperationException.class,()->engine.materialize(ALL,cache,budget()));assertEquals(0,cache.stats().builds());
            try(var result=engine.query(ALL,budget())){assertEquals(2,readAll(result).size());}
        }
    }
    @Test void boundedBuildAndWaitAdmissionRejectsWithoutOpeningMoreSources() throws Exception {
        var source=new Source(10);source.entered=new CountDownLatch(1);source.release=new CountDownLatch(1);var engine=new EuphoryaEngine(source);
        var limits=new MaterializationPolicy(1<<20,1<<18,4,100,1,4096,1,0,Duration.ofMinutes(1));
        try(var cache=new MaterializedQueryCache(limits);var executor=Executors.newSingleThreadExecutor()) {
            var build=executor.submit(()->engine.materialize(ALL,cache,budget()));
            try {
                assertTrue(source.entered.await(5,TimeUnit.SECONDS));
                assertThrows(MaterializationCapacityException.class,()->engine.materialize(ALL,cache,budget()));
                assertThrows(MaterializationCapacityException.class,()->engine.materialize(QueryRequest.sparql(ALL.text()+" LIMIT 1","urn:"),cache,budget()));
                assertEquals(1,source.opens.get());assertEquals(1,cache.stats().activeBuilds());assertTrue(cache.stats().peakBytes()<=limits.maxBytes());
            }finally{source.release.countDown();}
            try(var result=build.get(5,TimeUnit.SECONDS)){assertEquals(10,result.rowCount());}
            assertEquals(0,cache.stats().reservedBytes());
        }
    }
}
