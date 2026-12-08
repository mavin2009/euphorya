package io.euphorya.rdf.store;

import io.euphorya.model.*;
import io.euphorya.source.*;
import io.euphorya.rdf.memory.MemoryRdfDataset;
import io.euphorya.rdf.store.internal.*;
import io.euphorya.storage.KeyValueStore;
import java.util.*;

/** Bounded native RDF store with immutable snapshots and atomic optional key/value persistence.
 * The initial implementation hydrates asserted data in memory; it is not a disk-indexed distributed store.
 */
public final class NativeRdfStore implements RdfGraphStore {
    private record State(Set<Quad> quads,Set<Optional<Term.Iri>> graphs,long revision,long bytes) {}
    private Snapshot cachedAsserted;
    private volatile State state;
    private final KeyValueStore persistence;
    private final int maxQuads;
    private final InferenceProfile inferenceProfile;
    private volatile boolean closed, failed;
    public NativeRdfStore(KeyValueStore persistence,int maxQuads,QueryBudget budget) {
        this(persistence,maxQuads,budget,InferenceProfile.RDFS);
    }
    public NativeRdfStore(KeyValueStore persistence,int maxQuads,QueryBudget budget,InferenceProfile profile) {
        this.inferenceProfile=Objects.requireNonNull(profile);
        if(maxQuads < 0) throw new IllegalArgumentException("Nonnegative store quota required");
        this.persistence=persistence;this.maxQuads=maxQuads==0?Integer.MAX_VALUE:maxQuads;
        try {
            var quads=new LinkedHashSet<Quad>();var graphs=new HashSet<Optional<Term.Iri>>();graphs.add(Optional.empty());
            if(persistence!=null) try(var tx=persistence.begin(KeyValueStore.Mode.READ)) {
                var format=tx.get(new byte[]{0});
                if(format.isPresent()&&!Arrays.equals(format.get(),new byte[]{1}))throw new IllegalStateException("Unsupported RDF store format");
                long loadedBytes=128;
                try(var rows=tx.range(new byte[]{1},new byte[]{3})) {
                    while(rows.hasNext()) {
                        budget.check(); if(format.isEmpty())throw new IllegalStateException("Missing RDF format header");
                        var decoded=RdfCodec.decode(rows.next().key());
                        if(decoded instanceof Quad q){quads.add(q);loadedBytes+=RdfsClosure.charge(q);}
                        else {graphs.add(Optional.of((Term.Iri)decoded));loadedBytes+=128L+4L*((Term.Iri)decoded).value().length();}
                        if(quads.size()>this.maxQuads||graphs.size()>this.maxQuads+1L||loadedBytes>budget.memoryBytes())
                            throw new LimitExceeded("Native recovery budget exceeded");
                    }
                }
            }
            long bytes=validate(quads,graphs,budget);state=new State(Set.copyOf(quads),Set.copyOf(graphs),0,bytes);
        }catch(RuntimeException error){if(persistence!=null)try{persistence.close();}catch(RuntimeException cleanup){error.addSuppressed(cleanup);}throw error;}
    }
    private void check(){if(closed||failed)throw new IllegalStateException("RDF store is closed or requires recovery");}
    private long validate(Set<Quad> quads,Set<Optional<Term.Iri>> graphs,QueryBudget budget) {
        budget.check();if(quads.size()>maxQuads||graphs.size()>maxQuads+1L)throw new LimitExceeded("Native store count limit exceeded");
        long bytes=128L*graphs.size();
        for(var q:quads){budget.check();if(q.graph().filter(g->!(g instanceof Term.Iri)).isPresent())throw new UnsupportedOperationException("IRI graph names required");bytes+=RdfsClosure.charge(q);}
        for(var graph:graphs)if(graph.isPresent())bytes+=4L*graph.get().value().length();
        if(bytes>budget.memoryBytes())throw new LimitExceeded("Native snapshot working-memory budget exceeded");
        return bytes;
    }
    /** Monotone committed generation; snapshots still pin their own immutable state. */
    public long revision(){check();return state.revision;}
    @Override public synchronized Snapshot snapshot(boolean inference,QueryBudget budget) {
        check();budget.check();var current=state;
        if(current.bytes>budget.memoryBytes())throw new LimitExceeded("Native snapshot working-memory budget exceeded");
        if(!inference&&cachedAsserted!=null&&cachedAsserted.revision()==current.revision)return cachedAsserted;
        var quads=!inference?current.quads:switch(inferenceProfile) {
            case RDFS -> RdfsClosure.compute(current.quads,maxQuads,budget);
            case OWL2_RL_CORE -> OwlRlClosure.compute(current.quads,maxQuads,budget);
        };
        var dataset=new MemoryRdfDataset("default",quads);budget.check();
        var result=new Snapshot(dataset,List.copyOf(quads),current.graphs,current.revision);
        if(!inference)cachedAsserted=result;return result;
    }
    @Override public synchronized MutationResult apply(List<RdfChange> changes,QueryBudget budget) {
        check();budget.check();changes=List.copyOf(changes);
        var old=state;var quads=new LinkedHashSet<>(old.quads);var graphs=new HashSet<>(old.graphs);
        boolean existed=changes.isEmpty()||graphs.contains(changes.getFirst().graph());
        for(var change:changes){budget.check();
            if(change.quads().stream().anyMatch(q->q.graph().filter(g->!(g instanceof Term.Iri)).isPresent()))
                throw new UnsupportedOperationException("IRI graph names required");
            var target=change.graph().map(g->(Term)g);
            switch(change.kind()) {
                case CLEAR_ALL -> quads.clear();
                case DROP_ALL -> {quads.clear();graphs.clear();graphs.add(Optional.empty());}
                case CLEAR_NAMED -> quads.removeIf(q->q.graph().isPresent());
                case DROP_NAMED -> {quads.removeIf(q->q.graph().isPresent());graphs.removeIf(Optional::isPresent);}
                case CLEAR_GRAPH -> {
                    if(!graphs.contains(change.graph())){if(change.silent())continue;throw new MissingGraph();}
                    quads.removeIf(q->q.graph().equals(target));
                }
                case CREATE_GRAPH -> {
                    if(graphs.contains(change.graph())){if(!change.silent())throw new GraphAlreadyExists();}
                    else graphs.add(change.graph());
                }
                case COPY_GRAPH, MOVE_GRAPH, ADD_GRAPH -> {
                    if(change.sourceGraph().equals(change.graph()))continue;
                    if(!graphs.contains(change.sourceGraph())) {
                        if(change.silent())continue;
                        throw new MissingGraph();
                    }
                    var source=change.sourceGraph().map(g->(Term)g);
                    var copied=quads.stream().filter(q->q.graph().equals(source)).toList();
                    if(change.kind()!=RdfChange.Kind.ADD_GRAPH)quads.removeIf(q->q.graph().equals(target));
                    graphs.add(change.graph());
                    for(var q:copied){budget.check();quads.add(new Quad(target,q.subject(),q.predicate(),q.object()));}
                    if(change.kind()==RdfChange.Kind.MOVE_GRAPH){
                        quads.removeIf(q->q.graph().equals(source));
                        if(change.sourceGraph().isPresent())graphs.remove(change.sourceGraph());
                    }
                }
                case ADD -> {quads.addAll(change.quads());for(var q:change.quads())graphs.add(q.graph().map(g->(Term.Iri)g));}
                case REMOVE -> quads.removeAll(change.quads());
                case MERGE_GRAPH, REPLACE_GRAPH -> {
                    if(change.kind()==RdfChange.Kind.REPLACE_GRAPH)quads.removeIf(q->q.graph().equals(target));
                    graphs.add(change.graph());for(var q:change.quads())quads.add(new Quad(target,q.subject(),q.predicate(),q.object()));
                }
                case DROP_GRAPH -> {
                    if(!graphs.contains(change.graph())){if(change.silent())continue;throw new MissingGraph();}
                    quads.removeIf(q->q.graph().equals(target));if(change.graph().isPresent())graphs.remove(change.graph());
                }
            }
            validate(quads,graphs,budget);
        }
        if(quads.equals(old.quads)&&graphs.equals(old.graphs))return new MutationResult(existed,old.revision);
        var next=new State(Set.copyOf(quads),Set.copyOf(graphs),Math.incrementExact(old.revision),validate(quads,graphs,budget));
        boolean commitStarted = false;
        if(persistence!=null)try(var tx=persistence.begin(KeyValueStore.Mode.WRITE)) {
            tx.put(new byte[]{0},new byte[]{1});
            for(var q:old.quads)if(!quads.contains(q)){budget.check();tx.delete(RdfCodec.quad(q));}
            for(var q:quads)if(!old.quads.contains(q)){budget.check();tx.put(RdfCodec.quad(q),new byte[0]);}
            for(var g:old.graphs)if(g.isPresent()&&!graphs.contains(g)){budget.check();tx.delete(RdfCodec.graph(g.get()));}
            for(var g:graphs)if(g.isPresent()&&!old.graphs.contains(g)){budget.check();tx.put(RdfCodec.graph(g.get()),new byte[0]);}
            budget.check();
            commitStarted = true; tx.commit();
        } catch(RuntimeException failure) { if(commitStarted) failed=true; throw failure; }
        else budget.check();
        state=next;cachedAsserted=null;return new MutationResult(existed,next.revision);
    }
    @Override public synchronized void close(){if(!closed){closed=true;cachedAsserted=null;if(persistence!=null)persistence.close();}}
}
