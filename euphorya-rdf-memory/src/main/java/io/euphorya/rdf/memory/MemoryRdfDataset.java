package io.euphorya.rdf.memory;

import io.euphorya.algebra.*;
import io.euphorya.model.*;
import io.euphorya.source.*;
import java.util.*;
import static io.euphorya.source.QueryMetrics.Counter.*;

/** Immutable owned RDF snapshot, with graph/subject/predicate/object and optional compound postings.
 * Construction is explicit native data creation, never an external-source ingest path.
 * Dataset/index memory is outside the per-query working-memory allowance.
 */
public final class MemoryRdfDataset implements RdfDataset {
    public enum IndexMode { BASIC, COMPOUND }
    private record Pair(Term first, Term second) {}
    private record PredicateScope(Optional<Term> graph, Term predicate) {}
    private record Counts(long rows, int subjects, int objects) {}
    private final String name;
    private final String version = UUID.randomUUID().toString();
    private final List<Quad> quads;
    private final Map<Optional<Term>, List<Quad>> graphs;
    private final Map<Term, List<Quad>> subjects, predicates, objects;
    private final Map<Pair, List<Quad>> subjectPredicates, predicateObjects;
    private final Map<PredicateScope, Counts> scopedCounts;
    private final Map<Term, Counts> predicateCounts;
    private final IndexMode indexMode;

    public MemoryRdfDataset(String name, Collection<Quad> input) {
        this(name, input, IndexMode.COMPOUND);
    }
    public MemoryRdfDataset(String name, Collection<Quad> input, IndexMode indexMode) {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("Dataset name required");
        this.name = name;
        this.indexMode = Objects.requireNonNull(indexMode);
        quads = List.copyOf(new LinkedHashSet<>(input)); // RDF graph membership is a set.
        graphs = index(Quad::graph); subjects = index(Quad::subject); predicates = index(Quad::predicate); objects = index(Quad::object);
        subjectPredicates = indexMode == IndexMode.COMPOUND ? index(q -> new Pair(q.subject(), q.predicate())) : Map.of();
        predicateObjects = indexMode == IndexMode.COMPOUND ? index(q -> new Pair(q.predicate(), q.object())) : Map.of();
        scopedCounts = counts(q -> new PredicateScope(q.graph(), q.predicate()));
        predicateCounts = counts(Quad::predicate);
    }
    public Optional<DataVersion> dataVersion(List<LogicalPlan.Match> patterns) { return Optional.of(DataVersion.snapshot(version)); }
    public String name() { return name; }
    public String version() { return version; }
    public int size() { return quads.size(); }
    public IndexMode indexMode() { return indexMode; }
    private <K> Map<K, Counts> counts(java.util.function.Function<Quad,K> key) {
        class Builder { long rows; final Set<Term> subjects = new HashSet<>(), objects = new HashSet<>(); }
        var builders = new HashMap<K,Builder>();
        for (var quad : quads) {
            var b = builders.computeIfAbsent(key.apply(quad), ignored -> new Builder());
            b.rows++; b.subjects.add(quad.subject()); b.objects.add(quad.object());
        }
        var result = new HashMap<K,Counts>();
        builders.forEach((k,b) -> result.put(k,new Counts(b.rows,b.subjects.size(),b.objects.size())));
        return Map.copyOf(result);
    }
    private <K> Map<K, List<Quad>> index(java.util.function.Function<Quad, K> key) {
        var result = new HashMap<K, List<Quad>>();
        for (var quad : quads) result.computeIfAbsent(key.apply(quad), ignored -> new ArrayList<>()).add(quad);
        result.replaceAll((k,v) -> List.copyOf(v));
        return Map.copyOf(result);
    }

    public ScanSource source(LogicalPlan.Match pattern) { return new PatternSource(pattern); }

    private final class PatternSource implements ScanSource {
        private final LogicalPlan.Match pattern;
        private final Set<String> variables;
        private final Statistics statistics;
        PatternSource(LogicalPlan.Match pattern) { this(pattern,null); }
        PatternSource(LogicalPlan.Match pattern, Set<String> required) {
            this.pattern = Objects.requireNonNull(pattern);
            var vars = new TreeSet<String>();
            for (Slot slot : slots()) if (slot instanceof Slot.Variable v) vars.add(v.name());
            if (required != null && !vars.containsAll(required)) throw new IllegalArgumentException("Unknown projected variable");
            variables = required == null ? Set.copyOf(vars) : Set.copyOf(required);
            long rows = candidates(Map.of()).size();
            Counts predicateStats = predicateStatistics();
            if (predicateStats != null) rows = Math.min(rows, predicateStats.rows());
            var distinct = new HashMap<String,Double>();
            addNdv(distinct, pattern.subject(), predicateStats == null ? subjects.size() : predicateStats.subjects(), rows);
            addNdv(distinct, pattern.predicate(), predicates.size(), rows);
            addNdv(distinct, pattern.object(), predicateStats == null ? objects.size() : predicateStats.objects(), rows);
            if (pattern.graph() instanceof GraphScope.Named g) addNdv(distinct, g.name(), graphs.size(), rows);
            distinct.keySet().retainAll(variables);
            statistics = new Statistics(rows, distinct);
        }
        private void addNdv(Map<String,Double> counts, Slot slot, int global, long rows) {
            if (slot instanceof Slot.Variable v) counts.merge(v.name(), (double)Math.min(rows,global), Math::min);
        }
        private List<Slot> slots() {
            var result = new ArrayList<>(List.of(pattern.subject(), pattern.predicate(), pattern.object()));
            if (pattern.graph() instanceof GraphScope.Named g) result.add(g.name());
            return result;
        }
        @Override public Set<String> variables() { return variables; }
        @Override public Set<String> lookupVariables() { return variables; }
        @Override public Statistics statistics() { return statistics; }
        @Override public ScanSource project(Set<String> required) {
            var copy = Set.copyOf(required);
            if (!variables.containsAll(copy)) throw new IllegalArgumentException("Unknown projected variable");
            return copy.equals(variables) ? this : new PatternSource(pattern,copy);
        }
        private Counts predicateStatistics() {
            if (!(pattern.predicate() instanceof Slot.Constant p)) return null;
            if (pattern.graph() instanceof GraphScope.Default)
                return scopedCounts.getOrDefault(new PredicateScope(Optional.empty(),p.term()), new Counts(0,0,0));
            if (pattern.graph() instanceof GraphScope.Named g && g.name() instanceof Slot.Constant name)
                return scopedCounts.getOrDefault(new PredicateScope(Optional.of(name.term()),p.term()), new Counts(0,0,0));
            return predicateCounts.getOrDefault(p.term(),new Counts(0,0,0));
        }
        @Override public double lookupCost(String variable) {
            if (indexMode == IndexMode.COMPOUND && pattern.predicate() instanceof Slot.Constant)
                return ScanSource.super.lookupCost(variable);
            int keys = 1;
            if (pattern.subject() instanceof Slot.Variable v && v.name().equals(variable)) keys = Math.max(keys,subjects.size());
            if (pattern.predicate() instanceof Slot.Variable v && v.name().equals(variable)) keys = Math.max(keys,predicates.size());
            if (pattern.object() instanceof Slot.Variable v && v.name().equals(variable)) keys = Math.max(keys,objects.size());
            return 1 + Math.min(statistics.estimatedRows(), (double)quads.size()/keys);
        }
        private Term value(Slot slot, Map<String, QueryValue> bindings) {
            return switch (slot) {
                case Slot.Constant c -> c.term();
                case Slot.Variable v -> (Term)bindings.get(v.name());
            };
        }
        private List<Quad> candidates(Map<String, QueryValue> bindings) {
            List<Quad> best = quads;
            if (pattern.graph() instanceof GraphScope.Default) best = graphs.getOrDefault(Optional.empty(), List.of());
            else if (pattern.graph() instanceof GraphScope.Named g && value(g.name(), bindings) != null)
                best = graphs.getOrDefault(Optional.of(value(g.name(), bindings)), List.of());
            var slots = List.of(pattern.subject(), pattern.predicate(), pattern.object());
            var indexes = List.of(subjects, predicates, objects);
            for (int i = 0; i < slots.size(); i++) {
                Term term = value(slots.get(i), bindings);
                if (term != null) {
                    var found = indexes.get(i).getOrDefault(term, List.of());
                    if (found.size() < best.size()) best = found;
                }
            }
            if (indexMode == IndexMode.COMPOUND) {
                Term s = value(pattern.subject(), bindings), p = value(pattern.predicate(), bindings), o = value(pattern.object(), bindings);
                if (s != null && p != null) {
                    var found = subjectPredicates.getOrDefault(new Pair(s,p),List.of());
                    if (found.size() < best.size()) best = found;
                }
                if (p != null && o != null) {
                    var found = predicateObjects.getOrDefault(new Pair(p,o),List.of());
                    if (found.size() < best.size()) best = found;
                }
            }
            return best;
        }
        private boolean bind(Slot slot, Term term, Map<String,QueryValue> row) {
            if (slot instanceof Slot.Constant c) return c.term().equals(term);
            String name = ((Slot.Variable)slot).name();
            var previous = row.putIfAbsent(name, term);
            return previous == null || previous.equals(term);
        }
        @Override public CloseableIterator<QueryRow> open(Map<String,QueryValue> bindings, QueryBudget budget, QueryMetrics metrics) {
            budget.check();
            var fixedBindings = Map.copyOf(bindings);
            if (!variables.containsAll(fixedBindings.keySet()) || fixedBindings.values().stream().anyMatch(v -> !(v instanceof Term)))
                throw new IllegalArgumentException("RDF scan requires in-scope RDF term bindings");
            metrics.increment(fixedBindings.isEmpty() ? SCANS : LOOKUPS);
            var iterator = candidates(fixedBindings).iterator();
            metrics.increment(CURSORS_OPENED);
            return new CloseableIterator<>() {
                private boolean closed;
                private QueryRow next;
                @Override public boolean hasNext() {
                    if (closed) return false;
                    try {
                        budget.check();
                        if (next != null) return true;
                        while (iterator.hasNext()) {
                            budget.check();
                            var quad = iterator.next(); metrics.increment(EXAMINED);
                            if (pattern.graph() instanceof GraphScope.Default && quad.graph().isPresent()) continue;
                            if (pattern.graph() instanceof GraphScope.Named && quad.graph().isEmpty()) continue;
                            var row = new HashMap<String,QueryValue>(fixedBindings);
                            if (!bind(pattern.subject(), quad.subject(), row) || !bind(pattern.predicate(), quad.predicate(), row)
                                    || !bind(pattern.object(), quad.object(), row)) continue;
                            if (pattern.graph() instanceof GraphScope.Named g && !bind(g.name(), quad.graph().orElseThrow(), row)) continue;
                            // Match with the original schema first, including hidden repeated variables/graph slots.
                            row.keySet().retainAll(variables);
                            next = new QueryRow(row); metrics.increment(SCAN_ROWS); return true;
                        }
                        close(); return false;
                    } catch (RuntimeException e) { close(); throw e; }
                }
                @Override public QueryRow next() {
                    if (!hasNext()) throw new NoSuchElementException();
                    var result = next; next = null; return result;
                }
                @Override public void close() { if (!closed) { closed = true; next = null; metrics.increment(CURSORS_CLOSED); } }
            };
        }
    }
}
