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
import static org.junit.jupiter.api.Assertions.*;

class AtomicMetadataTest {
    @TempDir Path directory;
    QueryBudget budget(){return new QueryBudget(32L<<20,0,Instant.now().plusSeconds(30),()->false);}
    @Test void receiptAndGraphCommitOrRollbackTogetherIncludingNoOps() {
        var raw=new MvStoreProvider().open(StorageConfig.local(directory.resolve("data.mv")));
        try(var graph=new IndexedRdfStore(raw,0,budget())){
            var quad=Quad.triple(new Term.Iri("urn:s"),new Term.Iri("urn:p"),new Term.Iri("urn:o"));var changes=List.of(RdfChange.add(List.of(quad)));
            byte[] key={(byte)0x70,99};
            assertThrows(IllegalStateException.class,()->graph.applyWithMetadata(changes,budget(),(tx,result)->{tx.put(key,new byte[]{1});throw new IllegalStateException("injected before commit");}));
            assertEquals(0,graph.revision());try(var tx=raw.begin(KeyValueStore.Mode.READ)){assertTrue(tx.get(key).isEmpty());}
            try(var snapshot=graph.snapshot(false,budget())){assertTrue(snapshot.quads().isEmpty());}
            var committed=graph.applyWithMetadata(changes,budget(),(tx,result)->tx.put(key,new byte[]{(byte)result.revision()}));
            assertEquals(1,committed.revision());try(var tx=raw.begin(KeyValueStore.Mode.READ)){assertArrayEquals(new byte[]{1},tx.get(key).orElseThrow());}
            graph.applyWithMetadata(changes,budget(),(tx,result)->tx.put(key,new byte[]{7}));
            assertEquals(1,graph.revision());try(var tx=raw.begin(KeyValueStore.Mode.READ)){assertArrayEquals(new byte[]{7},tx.get(key).orElseThrow());}
        }
        try(var graph=new IndexedRdfStore(new MvStoreProvider().open(StorageConfig.local(directory.resolve("data.mv"))),0,budget())){
            assertEquals(1,graph.revision());try(var snapshot=graph.snapshot(false,budget())){assertEquals(1,snapshot.quads().size());}
        }
    }
}
