package io.euphorya.source;

import io.euphorya.model.*;
import java.util.*;

/** Native graph mutations; external table sources are not writable through this contract. */
public interface RdfGraphStore extends AutoCloseable {
    /** A snapshot may pin a storage transaction. Always close it on its owning thread.
     * The four-argument constructor retains detached immutable-snapshot compatibility.
     * Pinned providers supply read-only lazy collections and a close action; quads() may
     * reject whole-store materialization at the query memory budget. Queries use dataset().
     */
    record Snapshot(RdfDataset dataset,List<Quad> quads,Set<Optional<Term.Iri>> graphs,long revision,Runnable release) implements AutoCloseable {
        public Snapshot(RdfDataset dataset,List<Quad> quads,Set<Optional<Term.Iri>> graphs,long revision){
            this(dataset,List.copyOf(quads),Set.copyOf(graphs),revision,()->{});
        }
        public Snapshot{Objects.requireNonNull(dataset);Objects.requireNonNull(quads);Objects.requireNonNull(graphs);Objects.requireNonNull(release);}
        public void close(){release.run();}
        /** Materialize just the requested graph, with an explicit working-memory bound. */
        public List<Quad> graphQuads(Optional<Term.Iri> graph,QueryBudget budget){
            io.euphorya.algebra.GraphScope scope=graph.<io.euphorya.algebra.GraphScope>map(g->new io.euphorya.algebra.GraphScope.Named(new io.euphorya.algebra.Slot.Constant(g))).orElseGet(io.euphorya.algebra.GraphScope.Default::new);
            var match=new io.euphorya.algebra.LogicalPlan.Match(scope,new io.euphorya.algebra.Slot.Variable("s"),new io.euphorya.algebra.Slot.Variable("p"),new io.euphorya.algebra.Slot.Variable("o"));
            var result=new ArrayList<Quad>();long bytes=0;
            try(var rows=dataset.source(match).open(Map.of(),budget,new QueryMetrics())){
                while(rows.hasNext()){
                    var row=rows.next();bytes+=512+2*io.euphorya.source.support.RowMemory.estimate(row);
                    if(bytes>budget.memoryBytes())throw new LimitExceeded("Graph materialization exceeds query budget");
                    result.add(new Quad(graph.map(g->(Term)g),(Term)row.values().get("s"),(Term.Iri)row.values().get("p"),(Term)row.values().get("o")));
                }
            }
            return List.copyOf(result);
        }
    }
    record MutationResult(boolean graphExisted, long revision) {}
    final class InconsistentOntology extends IllegalStateException { public InconsistentOntology() { super("Ontology is inconsistent under the configured inference profile"); } }
    final class GraphAlreadyExists extends IllegalStateException { public GraphAlreadyExists() {super("Graph already exists");} }
    final class MissingGraph extends IllegalStateException { public MissingGraph() { super("Graph does not exist"); } }
    final class LimitExceeded extends IllegalStateException { public LimitExceeded(String message) { super(message); } }
    default long revision(){throw new UnsupportedOperationException("Revision metadata unavailable");}
    Snapshot snapshot(boolean inference, QueryBudget budget);
    MutationResult apply(List<RdfChange> changes, QueryBudget budget);
    @Override void close();
}
