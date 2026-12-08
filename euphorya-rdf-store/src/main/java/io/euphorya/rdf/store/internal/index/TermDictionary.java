package io.euphorya.rdf.store.internal.index;

import io.euphorya.model.Term;
import io.euphorya.rdf.store.internal.RdfCodec;
import io.euphorya.source.QueryBudget;
import io.euphorya.storage.KeyValueStore;
import java.util.*;
import static io.euphorya.rdf.store.internal.index.IndexLayout.*;

/** Transaction-local bounded bidirectional caches; no collection grows with store size. */
public final class TermDictionary {
    private record Entry<V>(V value,long bytes){}
    private static final class Cache<K,V> {
        final long limit;long bytes;final LinkedHashMap<K,Entry<V>> entries=new LinkedHashMap<>(16,.75f,true);
        Cache(long limit){this.limit=limit;}
        V get(K key){var entry=entries.get(key);return entry==null?null:entry.value();}
        void put(K key,V value,long charge){
            var previous=entries.remove(key);if(previous!=null)bytes-=previous.bytes();
            if(charge>limit)return;
            while(charge>limit-bytes){var removed=entries.pollFirstEntry();bytes-=removed.getValue().bytes();}
            entries.put(key,new Entry<>(value,charge));bytes+=charge;
        }
        void clear(){entries.clear();bytes=0;}
    }
    private final KeyValueStore.Transaction tx;
    private final QueryBudget budget;
    private final Cache<Term,Long> ids;
    private final Cache<Long,Term> terms;
    public TermDictionary(KeyValueStore.Transaction tx,QueryBudget budget){
        this.tx=tx;this.budget=budget;long each=Math.min(4L<<20,budget.memoryBytes()/16);ids=new Cache<>(each);terms=new Cache<>(each);
    }
    public long find(Term term){
        budget.check();var cached=ids.get(term);if(cached!=null)return cached;
        byte[] encoded=RdfCodec.termBytes(term);long value=tx.get(prefixed(TERM,encoded)).map(IndexLayout::number).orElse(-1L);
        ids.put(term,value,256+2L*encoded.length);return value;
    }
    public long intern(Term term,Metadata metadata){
        long old=find(term);if(old>0)return old;
        long id=metadata.nextId;metadata.nextId=Math.incrementExact(id);byte[] encoded=RdfCodec.termBytes(term);
        tx.put(prefixed(TERM,encoded),number(id));tx.put(key(ID,id),encoded);
        long charge=256+2L*encoded.length;ids.put(term,id,charge);terms.put(id,term,charge);return id;
    }
    public Term term(long id){
        budget.check();if(id<1)throw new IllegalStateException("Invalid dictionary ID");var cached=terms.get(id);if(cached!=null)return cached;
        byte[] encoded=tx.get(key(ID,id)).orElseThrow(()->new IllegalStateException("Missing RDF dictionary term"));
        var term=RdfCodec.decodeTerm(encoded);terms.put(id,term,256+2L*encoded.length);return term;
    }
    public void close(){ids.clear();terms.clear();}
}
