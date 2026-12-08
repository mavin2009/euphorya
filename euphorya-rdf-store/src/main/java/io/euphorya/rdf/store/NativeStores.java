package io.euphorya.rdf.store;

import io.euphorya.source.*;
import io.euphorya.storage.KeyValueStore;
import java.util.Arrays;

/** Format-aware native-store entry point. Existing v1 files retain their compatibility reader. */
public final class NativeStores {
    private NativeStores(){}
    public static RdfGraphStore open(KeyValueStore persistence,int maxQuads,QueryBudget budget,InferenceProfile profile){
        if(persistence==null)return new NativeRdfStore(null,maxQuads,budget,profile);
        try{
            boolean legacy;
            try(var tx=persistence.begin(KeyValueStore.Mode.READ)){legacy=tx.get(new byte[]{0}).map(value->Arrays.equals(value,new byte[]{1})).orElse(false);}
            return legacy?new NativeRdfStore(persistence,maxQuads,budget,profile):new IndexedRdfStore(persistence,maxQuads,budget,profile);
        }catch(RuntimeException|Error failure){try{persistence.close();}catch(RuntimeException cleanup){failure.addSuppressed(cleanup);}throw failure;}
    }
}
