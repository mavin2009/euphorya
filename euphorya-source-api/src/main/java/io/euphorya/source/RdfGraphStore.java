package io.euphorya.source;

import io.euphorya.model.*;
import java.util.*;

/** Native graph mutations; external table sources are not writable through this contract. */
public interface RdfGraphStore extends AutoCloseable {
    record Snapshot(RdfDataset dataset, List<Quad> quads, Set<Optional<Term.Iri>> graphs, long revision) {
        public Snapshot { quads = List.copyOf(quads); graphs = Set.copyOf(graphs); }
    }
    record MutationResult(boolean graphExisted, long revision) {}
    final class InconsistentOntology extends IllegalStateException { public InconsistentOntology() { super("Ontology is inconsistent under the configured inference profile"); } }
    final class GraphAlreadyExists extends IllegalStateException { public GraphAlreadyExists() {super("Graph already exists");} }
    final class MissingGraph extends IllegalStateException { public MissingGraph() { super("Graph does not exist"); } }
    final class LimitExceeded extends IllegalStateException { public LimitExceeded(String message) { super(message); } }
    Snapshot snapshot(boolean inference, QueryBudget budget);
    MutationResult apply(List<RdfChange> changes, QueryBudget budget);
    @Override void close();
}
