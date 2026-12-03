package io.euphorya.rdf.store;

import io.euphorya.model.*;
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

class NativeRdfStoreTest {
    @TempDir Path dir;
    private QueryBudget budget(){return new QueryBudget(64L<<20,0,Instant.now().plusSeconds(30),()->false);}
    private Term.Iri iri(String s){return new Term.Iri(s);}
    private Quad q(String s,String p,String o){return new Quad(Optional.empty(),iri(s),iri(p),iri(o));}
    @Test void snapshotsAreIsolatedAndFailedBatchesNeverPublish() {
        try(var store=new NativeRdfStore(null,2,budget())) {
            var a=q("urn:a","urn:p","urn:o");var b=q("urn:b","urn:p","urn:o");var c=q("urn:c","urn:p","urn:o");
            store.apply(List.of(RdfChange.add(List.of(a))),budget());var snapshot=store.snapshot(false,budget());
            assertThrows(IllegalStateException.class,()->store.apply(List.of(RdfChange.add(List.of(b)),RdfChange.add(List.of(c))),budget()));
            assertEquals(List.of(a),store.snapshot(false,budget()).quads());
            store.apply(List.of(RdfChange.add(List.of(b))),budget());assertEquals(List.of(a),snapshot.quads());
            var cancelled=new QueryBudget(1<<20,0,Instant.now().plusSeconds(10),()->true);
            assertThrows(IllegalStateException.class,()->store.apply(List.of(RdfChange.remove(List.of(a))),cancelled));
            assertEquals(2,store.snapshot(false,budget()).quads().size());
        }
    }
    @Test void persistenceRestoresScopedBlanksLiteralsAndEmptyGraphs() {
        var path=dir.resolve("native.mv");var g=Optional.of(iri("urn:empty"));
        var quad=new Quad(Optional.of(iri("urn:g")),new Term.BlankNode("scope","b"),iri("urn:p"),new Term.Literal("café\n中文",iri("http://www.w3.org/2001/XMLSchema#string"),Optional.empty()));
        try(var store=new NativeRdfStore(new MvStoreProvider().open(StorageConfig.local(path)),100,budget())) {
            store.apply(List.of(RdfChange.add(List.of(quad)),new RdfChange(RdfChange.Kind.REPLACE_GRAPH,g,List.of())),budget());
        }
        try(var store=new NativeRdfStore(new MvStoreProvider().open(StorageConfig.local(path)),100,budget())) {
            assertEquals(List.of(quad),store.snapshot(false,budget()).quads());
            assertTrue(store.snapshot(false,budget()).graphs().contains(g));
            store.apply(List.of(new RdfChange(RdfChange.Kind.DROP_GRAPH,g,List.of()),RdfChange.remove(List.of(quad))),budget());
        }
        try(var store=new NativeRdfStore(new MvStoreProvider().open(StorageConfig.local(path)),100,budget())) {
            assertTrue(store.snapshot(false,budget()).quads().isEmpty());assertFalse(store.snapshot(false,budget()).graphs().contains(g));
        }
    }
    @Test void inferenceIsGraphLocalBoundedAndRetractsAfterDeletion() {
        String r="http://www.w3.org/2000/01/rdf-schema#",t="http://www.w3.org/1999/02/22-rdf-syntax-ns#type";
        var schema=q("urn:A",r+"subClassOf","urn:B");
        var asserted=List.of(schema,q("urn:B",r+"subClassOf","urn:A"),q("urn:x",t,"urn:A"),q("urn:p",r+"subPropertyOf","urn:q"),q("urn:q",r+"domain","urn:D"),q("urn:q",r+"range","urn:R"),q("urn:x","urn:p","urn:y"),new Quad(Optional.of(iri("urn:g")),iri("urn:z"),iri(t),iri("urn:A")));
        try(var store=new NativeRdfStore(null,100,budget())) {
            store.apply(List.of(RdfChange.add(asserted)),budget());var inferred=store.snapshot(true,budget()).quads();
            assertTrue(inferred.containsAll(List.of(q("urn:x",t,"urn:B"),q("urn:x",t,"urn:D"),q("urn:y",t,"urn:R"),q("urn:x","urn:q","urn:y"))));
            assertFalse(inferred.contains(new Quad(Optional.of(iri("urn:g")),iri("urn:z"),iri(t),iri("urn:B"))));
            store.apply(List.of(RdfChange.remove(List.of(schema))),budget());
            assertFalse(store.snapshot(true,budget()).quads().contains(q("urn:x",t,"urn:B")));
            assertEquals(asserted.size()-1,store.snapshot(false,budget()).quads().size());
        }
        try(var store=new NativeRdfStore(null,asserted.size(),budget())) {
            store.apply(List.of(RdfChange.add(asserted)),budget());
            assertThrows(IllegalStateException.class,()->store.snapshot(true,budget()));
            assertEquals(asserted.size(),store.snapshot(false,budget()).quads().size());
        }
    }
    @Test void concurrentWritersDoNotLoseUpdatesAndDuplicateInsertIsIdempotent() throws Exception {
        try(var store=new NativeRdfStore(null,100,budget());var workers=Executors.newFixedThreadPool(4)) {
            var futures=new ArrayList<Future<?>>();
            for(int i=0;i<32;i++){int id=i;futures.add(workers.submit(()->store.apply(List.of(RdfChange.add(List.of(q("urn:s"+id,"urn:p","urn:o")))),budget())));}
            for(var future:futures)future.get(10,TimeUnit.SECONDS);
            var snapshot=store.snapshot(false,budget());assertEquals(32,snapshot.quads().size());
            store.apply(List.of(RdfChange.add(snapshot.quads())),budget());assertEquals(snapshot.revision(),store.snapshot(false,budget()).revision());
        }
    }
    private KeyValueStore failingStore(Path path, String phase) {
        var backing=new MvStoreProvider().open(StorageConfig.local(path));
        return new KeyValueStore() {
            public Transaction begin(Mode mode) {
                var tx=backing.begin(mode);
                return new Transaction() {
                    boolean committed;
                    public Optional<byte[]> get(byte[] key){return tx.get(key);}
                    public CloseableIterator<Entry> range(byte[] lower,byte[] upper){return tx.range(lower,upper);}
                    public void put(byte[] key,byte[] value){tx.put(key,value);if(phase.equals("write")&&key[0]==1)throw new IllegalStateException("Injected write failure");}
                    public void delete(byte[] key){tx.delete(key);}
                    public void commit(){tx.commit();committed=true;if(phase.equals("commit"))throw new IllegalStateException("Lost commit acknowledgement");}
                    public void close(){tx.close();if(committed&&phase.equals("close"))throw new IllegalStateException("Post-commit close failed");}
                };
            }
            public void close(){backing.close();}
        };
    }
    @Test void failedWritesRollBackAndUncertainCommitsRequireRecovery() {
        var quad=q("urn:s","urn:p","urn:o");
        for(String phase:List.of("write","commit","close")) {
            var path=dir.resolve(phase+".mv");
            try(var store=new NativeRdfStore(failingStore(path,phase),100,budget())) {
                assertThrows(IllegalStateException.class,()->store.apply(List.of(RdfChange.add(List.of(quad))),budget()));
                if(phase.equals("write"))assertTrue(store.snapshot(false,budget()).quads().isEmpty());
                else assertThrows(IllegalStateException.class,()->store.snapshot(false,budget()));
            }
            try(var recovered=new NativeRdfStore(new MvStoreProvider().open(StorageConfig.local(path)),100,budget())) {
                assertEquals(phase.equals("write")?List.of():List.of(quad),recovered.snapshot(false,budget()).quads());
            }
        }
    }
}
