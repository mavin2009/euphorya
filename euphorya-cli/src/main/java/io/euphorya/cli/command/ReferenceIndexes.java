package io.euphorya.cli.command;

import io.euphorya.model.Term;
import io.euphorya.rdf.memory.MemoryRdfDataset;
import io.euphorya.source.*;
import io.euphorya.text.lucene.LuceneRdfIndex;
import java.util.*;

/** At most two current generations (asserted/inferred); active requests lease retired generations. */
final class ReferenceIndexes implements AutoCloseable {
    private final RdfGraphStore store;private final Set<Term.Iri> predicates;
    private final Map<Boolean,Entry> current=new HashMap<>();private boolean closed;
    private final LuceneRdfIndex.Limits limits;
    private static final class Entry {
        final long revision;final LuceneRdfIndex dataset;int users;boolean retired;
        Entry(long revision,LuceneRdfIndex dataset){this.revision=revision;this.dataset=dataset;}
    }
    ReferenceIndexes(RdfGraphStore store,Set<Term.Iri> predicates,LuceneRdfIndex.Limits limits){this.store=store;this.predicates=Set.copyOf(predicates);this.limits=limits;}
    final class Lease implements AutoCloseable {
        private Entry entry;Lease(Entry entry){this.entry=entry;}
        RdfDataset dataset(){if(entry==null)throw new IllegalStateException("Reference lease closed");return entry.dataset;}
        public void close(){synchronized(ReferenceIndexes.this){if(entry==null)return;var old=entry;entry=null;if(--old.users==0&&old.retired)old.dataset.close();}}
    }
    synchronized Lease acquire(boolean inference,QueryBudget budget){
        budget.check();if(closed)throw new IllegalStateException("Reference indexes closed");
        var entry=current.get(inference);
        if(entry==null||entry.revision!=store.revision()){
            LuceneRdfIndex created;long revision;
            // Shared Lucene leases must never retain a thread-confined KV transaction.
            // This explicit, budgeted reference materialization remains separate from native query capacity.
            try(var snapshot=store.snapshot(inference,budget)){
                var quads=List.copyOf(snapshot.quads());revision=snapshot.revision();
                created=new LuceneRdfIndex(new MemoryRdfDataset("default",quads),quads,predicates,limits,budget);
            }
            var next=new Entry(revision,created);var old=current.put(inference,next);
            if(old!=null){old.retired=true;if(old.users==0)old.dataset.close();}entry=next;
        }
        budget.check();entry.users++;return new Lease(entry);
    }
    public synchronized void close(){
        if(closed)return;closed=true;RuntimeException failure=null;
        for(var entry:current.values()){entry.retired=true;if(entry.users==0)try{entry.dataset.close();}catch(RuntimeException e){if(failure==null)failure=e;else failure.addSuppressed(e);}}
        current.clear();if(failure!=null)throw failure;
    }
}
