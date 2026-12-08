package io.euphorya.rdf.store;

import io.euphorya.algebra.*;
import io.euphorya.model.*;
import io.euphorya.rdf.memory.MemoryRdfDataset;
import io.euphorya.source.*;
import io.euphorya.storage.*;
import io.euphorya.storage.mvstore.MvStoreProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class IndexedRdfStoreTest {
    @TempDir Path dir;
    QueryBudget budget(){return budget(64L<<20);}
    QueryBudget budget(long bytes){return new QueryBudget(bytes,0,Instant.now().plusSeconds(120),()->false);}
    Term.Iri iri(String s){return new Term.Iri("urn:"+s);}
    Quad q(int i){return new Quad(Optional.empty(),iri("s"+i),iri("p"+(i%3)),iri("o"+(i%7)));}
    IndexedRdfStore open(long quota){return new IndexedRdfStore(new MvStoreProvider().open(StorageConfig.local(dir.resolve("rdf.mv"))),quota,budget());}
    List<QueryRow> rows(RdfDataset data,LogicalPlan.Match pattern,Map<String,QueryValue> bindings){
        var result=new ArrayList<QueryRow>();try(var cursor=data.source(pattern).open(bindings,budget(),new QueryMetrics())){while(cursor.hasNext())result.add(cursor.next());}return result;
    }
    Map<QueryRow,Long> bag(List<QueryRow> rows){var bag=new HashMap<QueryRow,Long>();rows.forEach(r->bag.merge(r,1L,Long::sum));return bag;}
    @Test void everyIndexBindingAgreesWithMemoryIncludingNamedGraphsAndRepeatedVariables(){
        var data=new ArrayList<Quad>();for(int i=0;i<70;i++){data.add(q(i));data.add(new Quad(Optional.of(iri("g"+(i%2))),q(i).subject(),q(i).predicate(),q(i).object()));}
        data.add(new Quad(Optional.empty(),iri("self"),iri("p"),iri("self")));
        data.add(new Quad(Optional.empty(),new Term.BlankNode("scope","b"),iri("p"),new Term.Literal("café\n中文",iri("datatype"),Optional.empty())));
        var memory=new MemoryRdfDataset("expected",data);
        try(var store=open(0)){
            store.apply(List.of(RdfChange.add(data)),budget());
            try(var snap=store.snapshot(false,budget())){
                for(var graph:List.of(new GraphScope.Default(),new GraphScope.Named(new Slot.Variable("g")),new GraphScope.Named(new Slot.Constant(iri("g0")))))
                    for(int mask=0;mask<8;mask++){
                        var pattern=new LogicalPlan.Match(graph,(mask&1)==0?new Slot.Variable("s"):new Slot.Constant(iri("s3")),(mask&2)==0?new Slot.Variable("p"):new Slot.Constant(iri("p0")),(mask&4)==0?new Slot.Variable("o"):new Slot.Constant(iri("o3")));
                        assertEquals(bag(rows(memory,pattern,Map.of())),bag(rows(snap.dataset(),pattern,Map.of())),pattern.toString());
                        if((mask&1)==0)assertEquals(bag(rows(memory,pattern,Map.of("s",iri("s3")))),bag(rows(snap.dataset(),pattern,Map.of("s",iri("s3")))));
                    }
                var repeated=new LogicalPlan.Match(new GraphScope.Default(),new Slot.Variable("x"),new Slot.Variable("p"),new Slot.Variable("x"));
                assertEquals(bag(rows(memory,repeated,Map.of())),bag(rows(snap.dataset(),repeated,Map.of())));
                assertEquals(new HashSet<>(data),new HashSet<>(snap.quads()));
            }
        }
        try(var store=open(0);var snap=store.snapshot(false,budget())){assertEquals(new HashSet<>(data),new HashSet<>(snap.quads()));}
    }
    @Test void failedBatchesRollBackDictionaryIndexesCountsAndRevision(){
        try(var store=open(2)){
            store.apply(List.of(RdfChange.add(List.of(q(0)))),budget());long revision=store.revision();
            assertThrows(RdfGraphStore.LimitExceeded.class,()->store.apply(List.of(RdfChange.add(List.of(q(1),q(2)))),budget()));
            assertEquals(revision,store.revision());
            store.apply(List.of(RdfChange.add(List.of(q(0)))),budget());assertEquals(revision,store.revision());
            store.apply(List.of(RdfChange.add(List.of(q(3)))),budget());
        }
        try(var store=open(0);var snap=store.snapshot(false,budget())){assertEquals(Set.of(q(0),q(3)),new HashSet<>(snap.quads()));}
    }
    @Test void graphOperationsWalkMultipleChunksAndPreserveEmptyGraphs(){
        var data=new ArrayList<Quad>();for(int i=0;i<2200;i++)data.add(q(i));
        var g=Optional.of(iri("g"));var h=Optional.of(iri("h"));
        try(var store=open(0)){
            store.apply(List.of(RdfChange.add(data),new RdfChange(RdfChange.Kind.COPY_GRAPH,g,List.of(),Optional.empty(),false)),budget());
            try(var snap=store.snapshot(false,budget())){assertEquals(4400,snap.quads().size());assertEquals(2200,snap.graphQuads(g,budget()).size());}
            store.apply(List.of(new RdfChange(RdfChange.Kind.MOVE_GRAPH,h,List.of(),g,false),new RdfChange(RdfChange.Kind.CLEAR_GRAPH,Optional.empty(),List.of())),budget());
            try(var snap=store.snapshot(false,budget())){assertEquals(2200,snap.quads().size());assertFalse(snap.graphs().contains(g));assertTrue(snap.graphs().contains(h));}
            assertThrows(RdfGraphStore.MissingGraph.class,()->store.apply(List.of(RdfChange.add(List.of(q(9999))),new RdfChange(RdfChange.Kind.DROP_GRAPH,g,List.of())),budget()));
            store.apply(List.of(new RdfChange(RdfChange.Kind.CLEAR_NAMED,Optional.empty(),List.of())),budget());
            try(var snap=store.snapshot(false,budget())){assertEquals(0,snap.quads().size());assertTrue(snap.graphs().contains(h));}
            store.apply(List.of(new RdfChange(RdfChange.Kind.DROP_ALL,Optional.empty(),List.of())),budget());
            try(var snap=store.snapshot(false,budget())){assertEquals(Set.of(Optional.empty()),snap.graphs());}
        }
    }
    @Test void smallBudgetSupportsSelectiveQueriesWithoutWholeStoreHydration(){
        var data=new ArrayList<Quad>();for(int i=0;i<10000;i++)data.add(q(i));
        try(var store=open(0)){
            store.apply(List.of(RdfChange.add(data)),budget());
            try(var snap=store.snapshot(false,budget(8192))){
                assertEquals(10000,snap.quads().size());assertThrows(RdfGraphStore.LimitExceeded.class,()->List.copyOf(snap.quads()));
                var pattern=new LogicalPlan.Match(new GraphScope.Default(),new Slot.Constant(iri("s9999")),new Slot.Variable("p"),new Slot.Variable("o"));
                var source=snap.dataset().source(pattern);assertEquals(1,source.statistics().estimatedRows());
                var metrics=new QueryMetrics();try(var cursor=source.open(Map.of(),budget(8192),metrics)){assertTrue(cursor.hasNext());cursor.next();assertFalse(cursor.hasNext());}
                assertEquals(1,metrics.count(QueryMetrics.Counter.EXAMINED));
            }
        }
    }
    @Test void pinnedReaderBlocksWriterAndReleasesItsOpenCursor() throws Exception {
        try(var store=open(0);var pool=Executors.newSingleThreadExecutor()){
            store.apply(List.of(RdfChange.add(List.of(q(1)))),budget());
            var snapshot=store.snapshot(false,budget());
            var pattern=new LogicalPlan.Match(new GraphScope.Default(),new Slot.Variable("s"),new Slot.Variable("p"),new Slot.Variable("o"));
            var cursor=snapshot.dataset().source(pattern).open(Map.of(),budget(),new QueryMetrics());assertTrue(cursor.hasNext());
            var started=new CountDownLatch(1);var writer=pool.submit(()->{started.countDown();store.apply(List.of(RdfChange.add(List.of(q(2)))),budget());});
            assertTrue(started.await(5,TimeUnit.SECONDS));assertThrows(TimeoutException.class,()->writer.get(100,TimeUnit.MILLISECONDS));
            snapshot.close();snapshot.close();writer.get(10,TimeUnit.SECONDS);
            assertThrows(IllegalStateException.class,()->snapshot.dataset().source(pattern));
            try(var current=store.snapshot(false,budget())){assertEquals(2,current.quads().size());}
        }
    }
    @Test void factoryPreservesLegacyFormatAndInferenceIsGraphLocal() {
        var path=dir.resolve("legacy.mv");
        try(var legacy=new NativeRdfStore(new MvStoreProvider().open(StorageConfig.local(path)),100,budget())){legacy.apply(List.of(RdfChange.add(List.of(q(1)))),budget());}
        try(var legacy=NativeStores.open(new MvStoreProvider().open(StorageConfig.local(path)),0,budget(),InferenceProfile.RDFS);var snapshot=legacy.snapshot(false,budget())){assertInstanceOf(NativeRdfStore.class,legacy);assertEquals(List.of(q(1)),snapshot.quads());}
        var sub=new Term.Iri("http://www.w3.org/2000/01/rdf-schema#subClassOf");var type=new Term.Iri("http://www.w3.org/1999/02/22-rdf-syntax-ns#type");
        var schema=new Quad(Optional.empty(),iri("A"),sub,iri("B"));
        try(var store=open(0)){
            store.apply(List.of(RdfChange.add(List.of(schema,new Quad(Optional.empty(),iri("x"),type,iri("A")),new Quad(Optional.of(iri("g")),iri("y"),type,iri("A"))))),budget());
            try(var snapshot=store.snapshot(true,budget())) {
                assertTrue(snapshot.quads().contains(new Quad(Optional.empty(),iri("x"),type,iri("B"))));
                assertFalse(snapshot.quads().contains(new Quad(Optional.of(iri("g")),iri("y"),type,iri("B"))));
            }
            store.apply(List.of(RdfChange.remove(List.of(schema))),budget());
            try(var snapshot=store.snapshot(true,budget())){assertEquals(2,snapshot.quads().size());}
        }
    }
    @Test void persistedSketchesEstimateCardinalityAndResetOnEmpty() {
        var stats=new io.euphorya.rdf.store.internal.index.IndexStatistics();
        for(int i=1;i<=10000;i++)stats.add(new long[]{0,i,1,i%100+1});
        var restored=io.euphorya.rdf.store.internal.index.IndexStatistics.decode(stats.encode());
        assertEquals(10000,restored.rows);assertEquals(10000,restored.distinct(1),2500);assertEquals(1,restored.distinct(2),.1);assertEquals(100,restored.distinct(3),30);
        for(int i=0;i<10000;i++)restored.remove();assertEquals(0,restored.distinct(1));restored.add(new long[]{0,1,1,1});assertEquals(1,restored.distinct(1));
    }
    @Test void recoveryAndPlanningReadMetadataWithoutScanningEntries() {
        try(var store=open(0)){store.apply(List.of(RdfChange.add(List.of(q(1),q(2)))),budget());}
        var backing=new MvStoreProvider().open(StorageConfig.local(dir.resolve("rdf.mv")));
        var metadataOnly=new KeyValueStore(){
            public Transaction begin(Mode mode){var tx=backing.begin(mode);return new Transaction(){
                public Optional<byte[]> get(byte[] key){return tx.get(key);}
                public OptionalLong rangeCardinality(byte[] lo,byte[] hi){return tx.rangeCardinality(lo,hi);}
                public CloseableIterator<Entry> range(byte[] lo,byte[] hi){throw new AssertionError("Recovery/planning must not scan entries");}
                public void put(byte[] key,byte[] value){tx.put(key,value);}
                public void delete(byte[] key){tx.delete(key);}
                public void commit(){tx.commit();}
                public void close(){tx.close();}
            };}
            public void close(){backing.close();}
        };
        try(var store=new IndexedRdfStore(metadataOnly,0,budget(8192));var snapshot=store.snapshot(false,budget(8192))){
            var pattern=new LogicalPlan.Match(new GraphScope.Default(),new Slot.Constant(iri("s1")),new Slot.Variable("p"),new Slot.Variable("o"));
            assertEquals(1,snapshot.dataset().source(pattern).statistics().estimatedRows());
            assertEquals(2,snapshot.quads().size());
        }
    }
}
