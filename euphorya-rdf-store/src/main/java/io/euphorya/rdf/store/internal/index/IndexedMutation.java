package io.euphorya.rdf.store.internal.index;

import io.euphorya.model.*;
import io.euphorya.rdf.store.internal.RdfCodec;
import io.euphorya.source.*;
import io.euphorya.storage.KeyValueStore;
import java.nio.ByteBuffer;
import java.util.*;
import static io.euphorya.rdf.store.internal.index.IndexLayout.*;

/** An atomic delta writer. Graph-wide operations walk bounded key batches, never copy the database. */
public final class IndexedMutation implements AutoCloseable {
    private record StatKey(byte kind,long first,long second){
        byte[] bytes(){return kind==GRAPH_PREDICATE_COUNT?key(kind,first,second):key(kind,first);}
    }
    private final KeyValueStore.Transaction tx;
    private final Metadata metadata;
    private final QueryBudget budget;
    private final long maxQuads;
    private final TermDictionary dictionary;
    private final LinkedHashMap<StatKey,IndexStatistics> stats=new LinkedHashMap<>(16,.75f,true);
    private final int statLimit,chunkLimit;
    private boolean changed;
    private final boolean lexical,covering;
    public IndexedMutation(KeyValueStore.Transaction tx,Metadata metadata,long maxQuads,QueryBudget budget){
        if(budget.memoryBytes()<4096)throw new RdfGraphStore.LimitExceeded("Write budget too small");
        this.tx=tx;var format=tx.get(FORMAT).orElseThrow();covering=Arrays.equals(format,new byte[]{4});lexical=covering||Arrays.equals(format,new byte[]{3});this.metadata=metadata;this.maxQuads=maxQuads;this.budget=budget;dictionary=new TermDictionary(tx,budget);
        statLimit=(int)Math.max(1,Math.min(8192,budget.memoryBytes()/16/640));chunkLimit=(int)Math.max(1,Math.min(1024,budget.memoryBytes()/16/256));
    }
    private long graphId(Optional<Term.Iri> graph,boolean create){return graph.map(g->create?dictionary.intern(g,metadata):dictionary.find(g)).orElse(0L);}
    private boolean graphExists(long graph){return graph>=0&&tx.get(key(GRAPH,graph)).isPresent();}
    private void ensureGraph(long graph){
        if(graph==0)return;
        if(!graphExists(graph)){tx.put(key(GRAPH,graph),new byte[0]);metadata.graphs=Math.incrementExact(metadata.graphs);changed=true;}
    }
    private void dropGraph(long graph){if(graph!=0&&graphExists(graph)){tx.delete(key(GRAPH,graph));metadata.graphs--;changed=true;}}
    private IndexStatistics statistic(StatKey key){
        var existing=stats.get(key);if(existing!=null)return existing;
        if(stats.size()>=statLimit){var first=stats.pollFirstEntry();writeStat(first.getKey(),first.getValue());}
        var value=tx.get(key.bytes()).map(IndexStatistics::decode).orElseGet(IndexStatistics::new);stats.put(key,value);return value;
    }
    private void writeStat(StatKey key,IndexStatistics value){if(value.rows==0)tx.delete(key.bytes());else tx.put(key.bytes(),value.encode());}
    private void updateStatistics(long[] q,boolean add){
        var keys=List.of(new StatKey(GRAPH_COUNT,-1,0),new StatKey(GRAPH_COUNT,q[0],0),
                new StatKey(PREDICATE_COUNT,q[2],0),new StatKey(GRAPH_PREDICATE_COUNT,q[0],q[2]));
        for(var key:keys){var value=statistic(key);if(add)value.add(q);else value.remove();}
    }
    private void add(long[] quad){
        budget.check();if(tx.get(indexKey(0,quad)).isPresent())return;
        if(maxQuads>0&&metadata.quads>=maxQuads)throw new RdfGraphStore.LimitExceeded("Native quad quota exceeded");
        ensureGraph(quad[0]);
        byte[] payload=covering?RdfCodec.quad(new Quad(quad[0]==0?Optional.empty():Optional.of(dictionary.term(quad[0])),dictionary.term(quad[1]),(Term.Iri)dictionary.term(quad[2]),dictionary.term(quad[3]))):new byte[0];
        // Cover graph/subject and graph/predicate scans; keep the other four permutations compact.
        for(int order=0;order<ORDERS.length;order++)tx.put(indexKey(order,quad),order<2?payload:new byte[0]);
        if(lexical){var key=lexicalKey(quad);if(key!=null)tx.put(key,indexKey(0,quad));}
        metadata.quads=Math.incrementExact(metadata.quads);updateStatistics(quad,true);changed=true;
    }
    private void remove(long[] quad){
        budget.check();for(long value:quad)if(value<0)return;
        if(tx.get(indexKey(0,quad)).isEmpty())return;
        for(int order=0;order<ORDERS.length;order++)tx.delete(indexKey(order,quad));
        if(lexical){var key=lexicalKey(quad);if(key!=null)tx.delete(key);}
        metadata.quads--;updateStatistics(quad,false);changed=true;
    }
    private byte[] lexicalKey(long[] quad){
        var object=dictionary.term(quad[3]);if(!(object instanceof Term.Iri))return null;
        return LexicalIndex.key(quad[0],dictionary.term(quad[1]),(Term.Iri)dictionary.term(quad[2]),object);
    }
    private long[] identifiers(Quad quad,boolean create,Long graphOverride){
        budget.check();if(quad.graph().filter(g->!(g instanceof Term.Iri)).isPresent())throw new UnsupportedOperationException("IRI graph names required");
        long graph=graphOverride!=null?graphOverride:graphId(quad.graph().map(g->(Term.Iri)g),create);
        var terms=new Term[]{quad.subject(),quad.predicate(),quad.object()};var values=new long[]{graph,0,0,0};
        for(int i=0;i<3;i++)values[i+1]=create?dictionary.intern(terms[i],metadata):dictionary.find(terms[i]);return values;
    }
    /** Close the range before each mutation; the generic storage contract forbids write/live-range overlap. */
    private void walk(byte[] lower,byte[] upper,java.util.function.Consumer<long[]> action){
        byte[] resume=lower;
        while(true){
            budget.check();var batch=new ArrayList<byte[]>();
            try(var rows=tx.range(resume,upper)){while(batch.size()<chunkLimit&&rows.hasNext()){budget.check();batch.add(rows.next().key());}}
            if(batch.isEmpty())return;resume=IndexLayout.upper(batch.getLast());
            for(var raw:batch)action.accept(decodeKey(raw));
        }
    }
    private void clear(long graph){if(graph>=0){byte[] prefix=key(index(0),graph);walk(prefix,upper(prefix),this::remove);}}
    private void clearAll(boolean namedOnly){walk(namedOnly?key(index(0),1):new byte[]{index(0)},new byte[]{index(1)},this::remove);}
    private void dropNamed(){
        byte[] resume=key(GRAPH,1),end=new byte[]{(byte)(GRAPH+1)};
        while(true){
            budget.check();var batch=new ArrayList<byte[]>();
            try(var rows=tx.range(resume,end)){while(batch.size()<chunkLimit&&rows.hasNext())batch.add(rows.next().key());}
            if(batch.isEmpty())return;resume=upper(batch.getLast());
            for(var key:batch)dropGraph(ByteBuffer.wrap(key,1,8).getLong());
        }
    }
    public boolean apply(List<RdfChange> changes){
        boolean existed=changes.isEmpty()||graphExists(graphId(changes.getFirst().graph(),false));
        for(var change:changes){
            budget.check();long target=graphId(change.graph(),false);
            switch(change.kind()){
                case ADD -> {for(var quad:change.quads())add(identifiers(quad,true,null));}
                case REMOVE -> {for(var quad:change.quads())remove(identifiers(quad,false,null));}
                case MERGE_GRAPH,REPLACE_GRAPH -> {
                    target=graphId(change.graph(),true);if(change.kind()==RdfChange.Kind.REPLACE_GRAPH)clear(target);ensureGraph(target);
                    for(var quad:change.quads())add(identifiers(quad,true,target));
                }
                case CREATE_GRAPH -> {
                    if(graphExists(target)){if(!change.silent())throw new RdfGraphStore.GraphAlreadyExists();}
                    else ensureGraph(graphId(change.graph(),true));
                }
                case CLEAR_GRAPH,DROP_GRAPH -> {
                    if(!graphExists(target)){if(!change.silent())throw new RdfGraphStore.MissingGraph();}
                    else {clear(target);if(change.kind()==RdfChange.Kind.DROP_GRAPH)dropGraph(target);}
                }
                case CLEAR_ALL -> clearAll(false);
                case CLEAR_NAMED -> clearAll(true);
                case DROP_ALL -> {clearAll(false);dropNamed();}
                case DROP_NAMED -> {clearAll(true);dropNamed();}
                case COPY_GRAPH,MOVE_GRAPH,ADD_GRAPH -> {
                    if(change.sourceGraph().equals(change.graph()))continue;
                    long source=graphId(change.sourceGraph(),false);
                    if(!graphExists(source)){if(!change.silent())throw new RdfGraphStore.MissingGraph();continue;}
                    long destination=graphId(change.graph(),true);
                    if(change.kind()!=RdfChange.Kind.ADD_GRAPH)clear(destination);ensureGraph(destination);
                    byte[] prefix=key(index(0),source);
                    walk(prefix,upper(prefix),q->{long[] copy=q.clone();copy[0]=destination;add(copy);});
                    if(change.kind()==RdfChange.Kind.MOVE_GRAPH){clear(source);dropGraph(source);}
                }
            }
        }
        return existed;
    }
    public boolean changed(){return changed;}
    public void flush(){budget.check();for(var entry:stats.entrySet())writeStat(entry.getKey(),entry.getValue());stats.clear();}
    public void close(){dictionary.close();stats.clear();}
}
