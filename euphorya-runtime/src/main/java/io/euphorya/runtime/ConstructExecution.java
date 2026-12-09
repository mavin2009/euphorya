package io.euphorya.runtime;

import io.euphorya.algebra.RdfConstruction;
import io.euphorya.model.*;
import io.euphorya.source.*;
import io.euphorya.runtime.internal.support.MemoryAccount;
import java.util.*;

/** Streaming RDF graph construction. Exact set semantics retain a budgeted triple set;
 * exceeding that budget fails explicitly (there is no unbounded set or implicit spill).
 */
public final class ConstructExecution implements CloseableIterator<Quad> {
    private final QueryExecution solutions;
    private final List<RdfConstruction.Triple> template;
    private final QueryBudget budget;
    private final MemoryAccount memory;
    private final Set<Quad> seen = new HashSet<>();
    private final String scope = UUID.randomUUID().toString();
    private QueryRow row;
    private long solutionNumber, retained, rowBytes;
    private int position;
    private Quad next;
    private boolean closed;
    public ConstructExecution(QueryExecution solutions, List<RdfConstruction.Triple> template, QueryBudget budget) {
        this.solutions = Objects.requireNonNull(solutions); this.template = List.copyOf(template); this.budget = budget;
        memory = new MemoryAccount(budget.memoryBytes(), solutions.metrics());
    }
    public QueryMetrics metrics() { return solutions.metrics(); }
    @Override public boolean hasNext() {
        if (closed) return false;
        try {
            budget.check();
            if (next != null) return true;
            if (template.isEmpty()) { close(); return false; }
            while (true) {
                budget.check();
                if (row == null || position == template.size()) {
                    memory.release(rowBytes); rowBytes = 0; row = null;
                    if (!solutions.hasNext()) { close(); return false; }
                    row = solutions.next(); rowBytes = memory.retain(row);
                    solutionNumber = Math.incrementExact(solutionNumber); position = 0;
                }
                var triple = template.get(position++);
                var s = value(triple.subject()); var p = value(triple.predicate()); var o = value(triple.object());
                // SPARQL omits an invalid/unbound instantiated triple, not its other template triples.
                if (s == null || s instanceof Term.Literal || !(p instanceof Term.Iri predicate) || o == null) continue;
                var quad = Quad.triple(s, predicate, o);
                if (seen.contains(quad)) continue;
                retained += memory.retain(new QueryRow(Map.of("s", s, "p", p, "o", o)), 96);
                seen.add(quad); next = quad; return true;
            }
        } catch (RuntimeException failure) { close(); throw failure; }
    }
    private Term value(RdfConstruction.Value value) {
        return switch (value) {
            case RdfConstruction.Value.Constant c -> c.term();
            case RdfConstruction.Value.Variable v -> row.values().get(v.name()) instanceof Term term ? term : null;
            case RdfConstruction.Value.Blank b -> new Term.BlankNode(scope + ":" + solutionNumber, b.label());
        };
    }
    @Override public Quad next() {
        if (!hasNext()) throw new NoSuchElementException();
        var result = next; next = null; metrics().increment(QueryMetrics.Counter.CONSTRUCTED_TRIPLES); return result;
    }
    @Override public void close() {
        if (closed) return;
        closed = true;
        try { solutions.close(); }
        finally { seen.clear(); row = null; next = null; memory.release(retained + rowBytes); retained = 0; rowBytes = 0; }
    }
}
