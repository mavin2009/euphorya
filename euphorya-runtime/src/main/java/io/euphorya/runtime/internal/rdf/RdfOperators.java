package io.euphorya.runtime.internal.rdf;
import io.euphorya.runtime.internal.support.PullCursor;
import io.euphorya.runtime.internal.support.MemoryAccount;
import io.euphorya.runtime.*;

import io.euphorya.algebra.QueryLanguage;
import io.euphorya.model.*;
import io.euphorya.planner.*;
import io.euphorya.source.*;
import java.util.*;
import static io.euphorya.source.QueryMetrics.Counter.*;

/** RDF BGP and compatibility joins. No implicit Cypher/null equality or spill fallback. */
public final class RdfOperators implements QueryExecutor {
    private final Map<String, ScanSource> sources;
    public RdfOperators(Map<String, ScanSource> sources) { this.sources = Map.copyOf(sources); }
    @Override public QueryExecution execute(ExecutionPlan plan, QueryBudget budget) { return execute(plan, budget, List.of()); }
    public QueryExecution execute(ExecutionPlan plan, QueryBudget budget, List<ResultStage> stages) {
        budget.check();
        if (plan.language() != QueryLanguage.SPARQL_11) throw new UnsupportedOperationException("Cypher execution remains unimplemented");
        validate(plan.root());
        var metrics = new QueryMetrics();
        var context = new Context(budget, metrics, new MemoryAccount(budget.memoryBytes(), metrics));
        CloseableIterator<QueryRow> cursor = operator(plan.root(), context);
        for (var stage : stages) cursor = stage(cursor, stage, context);
        return new QueryExecution(cursor, metrics);
    }
    private record Context(QueryBudget budget, QueryMetrics metrics, MemoryAccount memory) {}
    private void validate(PhysicalPlan plan) {
        switch (plan) {
            case PhysicalPlan.Unit ignored -> { }
            case PhysicalPlan.Modify m -> validate(m.input());
            case PhysicalPlan.Filter f -> validate(f.input());
            case PhysicalPlan.Extend e -> validate(e.input());
            case PhysicalPlan.Values ignored -> { }
            case PhysicalPlan.Minus m -> {validate(m.left());validate(m.right());}
            case PhysicalPlan.Union u -> {validate(u.left());validate(u.right());}
            case PhysicalPlan.Scan s -> {
                var source = sources.get(s.relation().id());
                if (source == null || !source.variables().equals(s.variables())) throw new IllegalArgumentException("Missing/incompatible scan source: " + s.relation().id());
            }
            case PhysicalPlan.CompatibilityJoin j -> {
                validate(j.left()); validate(j.right());
                if (j.indexed() && (!(j.right() instanceof PhysicalPlan.Scan scan)
                        || scan.path().lookupKeys().isEmpty()
                        || !j.left().definitelyBoundVariables().containsAll(scan.path().lookupKeys())
                        || !sources.get(scan.relation().id()).lookupVariables().containsAll(scan.path().lookupKeys())))
                    throw new IllegalArgumentException("Compatibility index join requires a scan and guaranteed bound lookup keys");
            }
            case PhysicalPlan.Join j -> {
                if (!j.left().definitelyBoundVariables().equals(j.left().variables())
                        || !j.right().definitelyBoundVariables().equals(j.right().variables()))
                    throw new IllegalArgumentException("BGP join cannot consume nullable solutions");
                if (j.algorithm() == PhysicalPlan.Algorithm.SPILL_HASH) throw new UnsupportedOperationException("Disk spill not implemented");
                if (j.algorithm() == PhysicalPlan.Algorithm.HASH && (j.buildSide() == PhysicalPlan.BuildSide.NONE || shared(j).isEmpty()))
                    throw new IllegalArgumentException("Hash join requires keys and a build side");
                if ((j.algorithm() == PhysicalPlan.Algorithm.INDEX_NESTED_LOOP
                        || j.algorithm() == PhysicalPlan.Algorithm.BATCHED_INDEX_NESTED_LOOP
                        || j.algorithm() == PhysicalPlan.Algorithm.MEMOIZED_INDEX_NESTED_LOOP
                        || j.algorithm() == PhysicalPlan.Algorithm.INDEX_SEMI_JOIN)
                        && (!(j.right() instanceof PhysicalPlan.Scan) || shared(j).isEmpty()))
                    throw new IllegalArgumentException("Index join requires a right scan");
                validate(j.left()); validate(j.right());
            }
        }
    }
    private CloseableIterator<QueryRow> operator(PhysicalPlan plan, Context c) {
        return switch (plan) {
            case PhysicalPlan.Unit ignored -> new PullCursor(c.budget()) {
                private boolean emitted;
                @Override protected QueryRow fetch() { if (emitted) return null; emitted = true; return new QueryRow(Map.of()); }
                @Override protected void release() { }
            };
            case PhysicalPlan.Modify m -> switch(m.modifier()){
                case io.euphorya.algebra.SolutionModifier.Project p -> stage(operator(m.input(),c),new ResultStage.Project(p.variables()),c);
                case io.euphorya.algebra.SolutionModifier.Distinct ignored -> stage(operator(m.input(),c),new ResultStage.Distinct(),c);
                case io.euphorya.algebra.SolutionModifier.Slice s -> stage(operator(m.input(),c),new ResultStage.Slice(s.offset(),s.limit()),c);
                case io.euphorya.algebra.SolutionModifier.Order o -> new OrderCursor(()->operator(m.input(),c),o,c.budget(),c.metrics(),c.memory());
            };
            case PhysicalPlan.Filter f -> new PullCursor(c.budget()){
                private final CloseableIterator<QueryRow> input=operator(f.input(),c);
                protected QueryRow fetch(){while(input.hasNext()){c.budget().check();var row=input.next();c.metrics().increment(FILTER_TESTS);if(RdfExpressions.test(f.condition(),row))return row;}return null;}
                protected void release(){input.close();}
            };
            case PhysicalPlan.Extend e -> new PullCursor(c.budget()){
                private final CloseableIterator<QueryRow> input=operator(e.input(),c);
                protected QueryRow fetch(){
                    if(!input.hasNext())return null;
                    var row=input.next();var value=RdfExpressions.evaluate(e.expression(),row);
                    if(value.isEmpty())return row;
                    var result=new HashMap<>(row.values());result.put(e.variable(),value.get());return new QueryRow(result);
                }
                protected void release(){input.close();}
            };
            case PhysicalPlan.Minus m -> new MinusCursor(()->operator(m.left(),c),()->operator(m.right(),c),c.budget(),c.metrics(),c.memory());
            case PhysicalPlan.Values v -> new PullCursor(c.budget()){
                private final Iterator<QueryRow> rows=v.bindings().iterator();
                protected QueryRow fetch(){return rows.hasNext()?rows.next():null;}
                protected void release(){}
            };
            case PhysicalPlan.Union u -> new PullCursor(c.budget()){
                private CloseableIterator<QueryRow> input;private boolean right;
                protected QueryRow fetch(){
                    if(input==null)input=operator(u.left(),c);
                    if(input.hasNext())return input.next();
                    if(right)return null;
                    input.close();input=null;right=true;input=operator(u.right(),c);
                    return input.hasNext()?input.next():null;
                }
                protected void release(){if(input!=null)input.close();}
            };
            case PhysicalPlan.Scan s -> scan(s, Map.of(), c);
            case PhysicalPlan.CompatibilityJoin j -> new CompatibilityJoin(() -> operator(j.left(),c), row -> {
                if (!j.indexed()) return operator(j.right(),c);
                var bound = new HashMap<String,QueryValue>();
                for (String variable:j.right().variables())
                    if (row.values().containsKey(variable)) bound.put(variable,row.values().get(variable));
                return scan((PhysicalPlan.Scan)j.right(),bound,c);
            },j.optional(),c.budget(),c.metrics(),c.memory(),j.condition());
            case PhysicalPlan.Join j -> switch (j.algorithm()) {
                case HASH -> hash(j, c);
                case BATCHED_INDEX_NESTED_LOOP -> new BatchedIndexJoin(operator(j.left(),c),
                        sources.get(((PhysicalPlan.Scan)j.right()).relation().id()),
                        ((PhysicalPlan.Scan)j.right()).path().batchSize(), shared(j),c.budget(),c.metrics(),c.memory());
                case MEMOIZED_INDEX_NESTED_LOOP -> new MemoizedIndexJoin(operator(j.left(),c),
                        bound -> scan((PhysicalPlan.Scan)j.right(),bound,c), shared(j), c.budget(),c.metrics(),c.memory());
                case NESTED_LOOP, INDEX_NESTED_LOOP, INDEX_SEMI_JOIN -> nested(j, c);
                case SPILL_HASH -> throw new UnsupportedOperationException("Disk spill not implemented");
            };
        };
    }
    private CloseableIterator<QueryRow> scan(PhysicalPlan.Scan plan, Map<String,QueryValue> bindings, Context c) {
        return new PullCursor(c.budget()) {
            private CloseableIterator<QueryRow> input;
            @Override protected QueryRow fetch() {
                if (input == null) input = sources.get(plan.relation().id()).open(bindings, c.budget(), c.metrics());
                if (!input.hasNext()) return null;
                var row = input.next();
                if (!row.values().keySet().equals(plan.variables()) || row.values().values().stream().anyMatch(v -> !(v instanceof Term)))
                    throw new IllegalStateException("BGP scan must return fully-bound RDF terms");
                c.metrics().add(SCAN_VALUES,row.values().size());
                return row;
            }
            @Override protected void release() { if (input != null) input.close(); }
        };
    }
    private static List<String> shared(PhysicalPlan.Join plan) {
        return plan.left().variables().stream().filter(plan.right().variables()::contains).sorted().toList();
    }
    private static List<QueryValue> key(QueryRow row, List<String> keys) { return keys.stream().map(k -> row.values().get(k)).toList(); }
    private static QueryRow merge(QueryRow left, QueryRow right) {
        var values = new HashMap<>(left.values()); values.putAll(right.values()); return new QueryRow(values);
    }
    private CloseableIterator<QueryRow> hash(PhysicalPlan.Join plan, Context c) {
        boolean buildLeft = plan.buildSide() == PhysicalPlan.BuildSide.LEFT;
        var keys = shared(plan);
        return new PullCursor(c.budget()) {
            private final Map<List<QueryValue>, List<QueryRow>> table = new HashMap<>();
            private CloseableIterator<QueryRow> build, probe;
            private boolean initialized;
            private long bytes;
            private Iterator<QueryRow> matches = Collections.emptyIterator();
            private QueryRow probeRow;
            @Override protected QueryRow fetch() {
                if (!initialized) {
                    initialized = true;
                    build = operator(buildLeft ? plan.left() : plan.right(), c);
                    while (build.hasNext()) {
                        var row = build.next(); bytes += c.memory().retain(row);
                        table.computeIfAbsent(key(row, keys), ignored -> new ArrayList<>()).add(row);
                        c.metrics().increment(HASH_BUILD_ROWS);
                    }
                    build.close(); build = null;
                    if (table.isEmpty()) return null;
                    probe = operator(buildLeft ? plan.right() : plan.left(), c);
                }
                while (true) {
                    c.budget().check();
                    if (matches.hasNext()) { c.metrics().increment(JOIN_CANDIDATES); return merge(matches.next(), probeRow); }
                    if (probe == null || !probe.hasNext()) return null;
                    probeRow = probe.next(); matches = table.getOrDefault(key(probeRow, keys), List.of()).iterator();
                }
            }
            @Override protected void release() {
                try { if (build != null) build.close(); }
                finally { try { if (probe != null) probe.close(); }
                    finally { table.clear(); matches = Collections.emptyIterator(); probeRow = null; c.memory().release(bytes); bytes = 0; } }
            }
        };
    }
    private CloseableIterator<QueryRow> nested(PhysicalPlan.Join plan, Context c) {
        var keys = shared(plan);
        return new PullCursor(c.budget()) {
            private CloseableIterator<QueryRow> outer, inner;
            private QueryRow row;
            @Override protected QueryRow fetch() {
                if (outer == null) outer = operator(plan.left(), c);
                while (true) {
                    c.budget().check();
                    if (inner != null) {
                        while (inner.hasNext()) {
                            var candidate = inner.next(); c.metrics().increment(JOIN_CANDIDATES);
                            if (keys.stream().allMatch(k -> row.values().get(k).equals(candidate.values().get(k)))) {
                                if (plan.algorithm() == PhysicalPlan.Algorithm.INDEX_SEMI_JOIN) {
                                    inner.close(); inner = null; c.metrics().increment(SEMI_MATCHES); return row;
                                }
                                return merge(row, candidate);
                            }
                        }
                        inner.close(); inner = null;
                    }
                    if (!outer.hasNext()) return null;
                    row = outer.next();
                    if (plan.algorithm() == PhysicalPlan.Algorithm.INDEX_NESTED_LOOP
                            || plan.algorithm() == PhysicalPlan.Algorithm.INDEX_SEMI_JOIN) {
                        var bound = new HashMap<String,QueryValue>();
                        for (String k : keys) bound.put(k, row.values().get(k));
                        inner = scan((PhysicalPlan.Scan)plan.right(), bound, c);
                    } else inner = operator(plan.right(), c);
                }
            }
            @Override protected void release() {
                try { if (inner != null) inner.close(); }
                finally { if (outer != null) outer.close(); row = null; }
            }
        };
    }
    private CloseableIterator<QueryRow> stage(CloseableIterator<QueryRow> input, ResultStage stage, Context c) {
        return switch (stage) {
            case ResultStage.Project p -> new PullCursor(c.budget()) {
                @Override protected QueryRow fetch() {
                    if (!input.hasNext()) return null;
                    var row = input.next(); var result = new HashMap<String,QueryValue>();
                    for (String variable : p.variables()) if (row.values().containsKey(variable)) result.put(variable, row.values().get(variable));
                    return new QueryRow(result);
                }
                @Override protected void release() { input.close(); }
            };
            case ResultStage.Slice s -> new PullCursor(c.budget()) {
                private long skip = s.offset(), remaining = s.limit();
                @Override protected QueryRow fetch() {
                    if (remaining == 0) return null;
                    while (skip > 0 && input.hasNext()) { input.next(); skip--; }
                    if (!input.hasNext()) return null;
                    var row = input.next(); remaining--;
                    if (remaining == 0) input.close();
                    return row;
                }
                @Override protected void release() { input.close(); }
            };
            case ResultStage.Distinct ignored -> new PullCursor(c.budget()) {
                private final Set<QueryRow> seen = new HashSet<>();
                private long bytes;
                @Override protected QueryRow fetch() {
                    while (input.hasNext()) {
                        var row = input.next();
                        if (!seen.contains(row)) { bytes += c.memory().retain(row); seen.add(row); return row; }
                    }
                    return null;
                }
                @Override protected void release() { try { input.close(); } finally { seen.clear(); c.memory().release(bytes); bytes = 0; } }
            };
        };
    }
}
