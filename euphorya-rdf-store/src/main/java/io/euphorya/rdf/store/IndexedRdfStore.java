package io.euphorya.rdf.store;

import io.euphorya.model.*;
import io.euphorya.rdf.memory.MemoryRdfDataset;
import io.euphorya.rdf.store.internal.*;
import io.euphorya.rdf.store.internal.index.*;
import io.euphorya.source.*;
import io.euphorya.storage.KeyValueStore;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static io.euphorya.rdf.store.internal.index.IndexLayout.*;

/** Dictionary-encoded native RDF with six persistent indexes and transaction-scoped readers.
 * Zero maxQuads means no count quota. Disk capacity and request/query budgets still apply.
 * The storage adapter supplies isolation: concurrent readers or one atomic durable writer.
 */
public final class IndexedRdfStore implements RdfGraphStore {
    private final KeyValueStore storage;
    private final long maxQuads;
    private final InferenceProfile inferenceProfile;
    private final String identity;
    private volatile boolean closed,failed;
    public IndexedRdfStore(KeyValueStore storage,long maxQuads,QueryBudget budget){this(storage,maxQuads,budget,InferenceProfile.RDFS);}
    public IndexedRdfStore(KeyValueStore storage,long maxQuads,QueryBudget budget,InferenceProfile profile){
        this(storage,maxQuads,budget,profile,null);
    }
    /** Replicated providers supply one persistent identity shared by every materialization. */
    public IndexedRdfStore(KeyValueStore storage,long maxQuads,QueryBudget budget,InferenceProfile profile,String assignedIdentity){
        if(assignedIdentity!=null&&(assignedIdentity.isBlank()||assignedIdentity.length()>256))throw new IllegalArgumentException("Invalid assigned store identity");
        this.storage=Objects.requireNonNull(storage);this.maxQuads=maxQuads;inferenceProfile=Objects.requireNonNull(profile);
        if(maxQuads<0)throw new IllegalArgumentException("Nonnegative quad quota required");
        try(var tx=storage.begin(KeyValueStore.Mode.WRITE)){
            budget.check();var format=tx.get(FORMAT);
            if(format.isEmpty()){
                // Do not silently reinterpret a nonempty key/value database as RDF.
                try(var entries=tx.range(new byte[0],new byte[]{(byte)255})){if(entries.hasNext())throw new IllegalStateException("Nonempty unversioned RDF store");}
                tx.put(FORMAT,new byte[]{4});tx.put(META,new Metadata(0,0,1,1).encode());tx.put(key(GRAPH,0),new byte[0]);
                tx.put(IDENTITY,(assignedIdentity==null?UUID.randomUUID().toString():assignedIdentity).getBytes(StandardCharsets.UTF_8));
            }else if(!Arrays.equals(format.get(),new byte[]{2})&&!Arrays.equals(format.get(),new byte[]{3})&&!Arrays.equals(format.get(),new byte[]{4}))throw new IllegalStateException("Unsupported indexed RDF format");
            var metadata=Metadata.read(tx);
            if(maxQuads>0&&metadata.quads>maxQuads)throw new LimitExceeded("Stored RDF exceeds configured quad quota");
            var count=tx.rangeCardinality(new byte[]{index(0)},new byte[]{index(1)});
            if(count.isPresent()&&count.getAsLong()!=metadata.quads)throw new IllegalStateException("RDF index/count mismatch");
            identity=new String(tx.get(IDENTITY).orElseThrow(()->new IllegalStateException("Missing RDF identity")),StandardCharsets.UTF_8);
            if(assignedIdentity!=null&&!identity.equals(assignedIdentity))throw new IllegalStateException("Assigned RDF identity differs from persisted identity");
            budget.check();tx.commit();
        }catch(RuntimeException|Error failure){try{storage.close();}catch(RuntimeException cleanup){failure.addSuppressed(cleanup);}throw failure;}
    }
    private void check(){if(closed||failed)throw new IllegalStateException("RDF store closed or requires recovery");}
    public long revision(){check();try(var tx=storage.begin(KeyValueStore.Mode.READ)){return Metadata.read(tx).revision;}}
    public Snapshot snapshot(boolean inference,QueryBudget budget){
        check();budget.check();var tx=storage.begin(KeyValueStore.Mode.READ);IndexedReadView view=null;
        try{
            var metadata=Metadata.read(tx);view=new IndexedReadView(tx,metadata,identity,budget);
            if(!inference)return new Snapshot(view,view.quads(),view.graphs(),metadata.revision,view::close);
            // Reasoning is explicitly bounded materialization; native query capacity is independent.
            var asserted=new LinkedHashSet<>(view.quads());var graphs=Set.copyOf(view.graphs());view.close();view=null;
            int limit=maxQuads==0?Integer.MAX_VALUE:(int)Math.min(Integer.MAX_VALUE,maxQuads);
            var inferred=switch(inferenceProfile){case RDFS->RdfsClosure.compute(asserted,limit,budget);case OWL2_RL_CORE->OwlRlClosure.compute(asserted,limit,budget);};
            return new Snapshot(new MemoryRdfDataset("default",inferred),List.copyOf(inferred),graphs,metadata.revision);
        }catch(RuntimeException|Error failure){try{if(view!=null)view.close();else tx.close();}catch(RuntimeException cleanup){failure.addSuppressed(cleanup);}throw failure;}
    }
    public MutationResult apply(List<RdfChange> changes,QueryBudget budget){
        return applyWithMetadata(changes,budget,null);
    }
    /** Trusted storage composition hook for a durable outcome receipt. Runs inside the same
     * write transaction, including no-op mutations. Callback failure rolls everything back.
     * Metadata extensions must use a separately reserved namespace and cannot reenter the store.
     */
    public MutationResult applyWithMetadata(List<RdfChange> changes,QueryBudget budget,
            java.util.function.BiConsumer<KeyValueStore.Transaction,MutationResult> metadataWriter){
        check();budget.check();changes=List.copyOf(changes);boolean commitStarted=false;
        try(var tx=storage.begin(KeyValueStore.Mode.WRITE)){
            budget.check();var metadata=Metadata.read(tx);
            try(var mutation=new IndexedMutation(tx,metadata,maxQuads,budget)){
                boolean existed=mutation.apply(changes);
                if(!mutation.changed()&&metadataWriter==null)return new MutationResult(existed,metadata.revision);
                if(mutation.changed()){
                    mutation.flush();metadata.revision=Math.incrementExact(metadata.revision);tx.put(META,metadata.encode());
                }
                var result=new MutationResult(existed,metadata.revision);
                if(metadataWriter!=null)metadataWriter.accept(tx,result);
                budget.check();commitStarted=true;tx.commit();return result;
            }
        }catch(RuntimeException|Error failure){if(commitStarted)failed=true;throw failure;}
    }
    public void close(){if(!closed){storage.close();closed=true;}}
}
