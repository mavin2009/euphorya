package io.euphorya.engine;
import io.euphorya.engine.internal.compile.SelectCompiler;
import io.euphorya.engine.internal.compile.QueryTemplate;
import io.euphorya.engine.internal.cache.PreparedQueryCache;
import io.euphorya.engine.internal.cache.PlanMetadataWeight;
import io.euphorya.engine.internal.admission.CompilationAdmission;

import io.euphorya.algebra.*;
import io.euphorya.cypher.CypherFrontend;
import io.euphorya.model.Binding;
import io.euphorya.model.QueryRow;
import io.euphorya.model.CloseableIterator;
import io.euphorya.sparql.SparqlFrontend;
import io.euphorya.source.QueryBudget;
import io.euphorya.planner.PlannerOptions;
import io.euphorya.source.RdfDataset;
import io.euphorya.source.PropertyGraphSource;
import io.euphorya.planner.GraphPlanner;
import io.euphorya.source.PlanningVersion;
import io.euphorya.runtime.QueryExecution;
import io.euphorya.model.Term;
import java.util.Collection;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/** Language dispatch over source-scoped RDF and property-graph views. */
public final class EuphoryaEngine {
    private final Map<QueryLanguage, QueryFrontend> frontends;
    private final RdfDataset dataset;
    private final PropertyGraphSource graph;
    private final PreparedQueryCache<QueryRequest, QueryTemplate> templates;
    private final PlanCachePolicy cachePolicy;
    private final CompilationAdmission admission;
    private record SelectKey(QueryRequest request, PlanningVersion version, PlannerOptions options) {}
    private record CypherKey(QueryRequest request, PlanningVersion version) {}
    private final PreparedQueryCache<SelectKey, PreparedSelect> cache;
    private final PreparedQueryCache<CypherKey, PreparedCypher> cypherCache;
    public EuphoryaEngine() { this(List.of(new SparqlFrontend(), new CypherFrontend())); }
    public EuphoryaEngine(RdfDataset dataset) { this(List.of(new SparqlFrontend(), new CypherFrontend()), java.util.Objects.requireNonNull(dataset)); }
    public EuphoryaEngine(Collection<? extends QueryFrontend> implementations) {
        this(implementations, null);
    }
    public EuphoryaEngine(RdfDataset dataset, PropertyGraphSource graph) {
        this(List.of(new SparqlFrontend(),new CypherFrontend()),dataset,graph);
    }
    public EuphoryaEngine(RdfDataset dataset, PropertyGraphSource graph, PlanCachePolicy policy) {
        this(List.of(new SparqlFrontend(), new CypherFrontend()), dataset, graph, policy);
    }
    public EuphoryaEngine(RdfDataset dataset, PropertyGraphSource graph, PlanCachePolicy cachePolicy, PreparationPolicy preparationPolicy) {
        this(List.of(new SparqlFrontend(), new CypherFrontend()), dataset, graph, cachePolicy, preparationPolicy);
    }
    private EuphoryaEngine(Collection<? extends QueryFrontend> implementations, RdfDataset dataset) { this(implementations,dataset,null); }
    private EuphoryaEngine(Collection<? extends QueryFrontend> implementations, RdfDataset dataset, PropertyGraphSource graph) {
        this(implementations, dataset, graph, PlanCachePolicy.defaults());
    }
    EuphoryaEngine(Collection<? extends QueryFrontend> implementations, RdfDataset dataset, PropertyGraphSource graph, PlanCachePolicy policy) {
        this(implementations, dataset, graph, policy, PreparationPolicy.defaults());
    }
    EuphoryaEngine(Collection<? extends QueryFrontend> implementations, RdfDataset dataset, PropertyGraphSource graph,
                  PlanCachePolicy policy, PreparationPolicy preparationPolicy) {
        admission = new CompilationAdmission(preparationPolicy);
        cachePolicy = java.util.Objects.requireNonNull(policy);
        templates = new PreparedQueryCache<>(policy.templates(),
                (request, template) -> PlanMetadataWeight.template(request, template, policy.templates().maxEntryBytes()), admission);
        cache = new PreparedQueryCache<>(policy.sparql(),
                (key, plan) -> PlanMetadataWeight.sparql(key.request(), key.version(), plan, policy.sparql().maxEntryBytes()), admission);
        cypherCache = new PreparedQueryCache<>(policy.cypher(),
                (key, plan) -> PlanMetadataWeight.cypher(key.request(), key.version(), plan, policy.cypher().maxEntryBytes()), admission);
        this.graph=graph;
        this.dataset = dataset;
        var registry = new EnumMap<QueryLanguage, QueryFrontend>(QueryLanguage.class);
        for (var frontend : implementations)
            if (registry.putIfAbsent(frontend.language(), frontend) != null)
                throw new IllegalArgumentException("Duplicate frontend for " + frontend.language());
        frontends = Map.copyOf(registry);
    }
    public ParsedQuery parse(QueryRequest request) {
        var frontend = frontends.get(request.language());
        if (frontend == null) throw new UnsupportedOperationException("Frontend not installed: " + request.language());
        return frontend.parse(request);
    }
    /** Existing SPARQL convenience API remains source compatible. */
    public LogicalPlan parse(String query, String baseIri) { return parse(QueryRequest.sparql(query, baseIri)).plan(); }
    public PreparedSelect prepare(QueryRequest request, QueryBudget budget) {
        return prepare(request, PlannerOptions.defaults(budget.memoryBytes()), budget);
    }
    public PreparedSelect prepare(QueryRequest request, PlannerOptions options, QueryBudget budget) {
        budget.check();
        if (request.text().length() > 65_536) throw new IllegalArgumentException("Query text exceeds 65536 characters");
        if (dataset == null) throw new UnsupportedOperationException("Attach an RDF dataset to execute SELECT");
        if (options.memoryBytes() > budget.memoryBytes()) throw new IllegalArgumentException("Planner memory exceeds execution budget");
        var template = template(request, budget);
        var version = dataset.planningVersion(template.rdfPatterns());
        var result = cache.get(new SelectKey(request, version, options), () -> {
            var compiled = new SelectCompiler().compile(template.parsed(), dataset, options, budget);
            budget.check();
            requireStablePlanningVersion(version, dataset.planningVersion(template.rdfPatterns()));
            return compiled;
        }, () -> {
            budget.check(); requireStablePlanningVersion(version, dataset.planningVersion(template.rdfPatterns()));
        });
        budget.check(); return result;
    }
    /** ASK uses the same lowering, optimizer, source versions and bounded streaming runtime as SELECT. */
    public PreparedAsk prepareAsk(QueryRequest request, QueryBudget budget) {
        budget.check();
        if(dataset==null)throw new UnsupportedOperationException("Attach an RDF dataset to execute ASK");
        if(request.text().length()>65_536)throw new IllegalArgumentException("Query text exceeds 65536 characters");
        try(var permit=admission.acquire(budget::check)) {
            var syntax=QueryTemplate.of(new SparqlFrontend().parseAsk(request));
            var version=dataset.planningVersion(syntax.rdfPatterns());
            var compiled=new SelectCompiler().compile(syntax.parsed(),dataset,PlannerOptions.defaults(budget.memoryBytes()),budget);
            budget.check();requireStablePlanningVersion(version,dataset.planningVersion(syntax.rdfPatterns()));
            return new PreparedAsk(compiled);
        }
    }
    public boolean ask(QueryRequest request,QueryBudget budget) { return prepareAsk(request,budget).execute(budget); }
    /** Graph construction runs after the same costed solution algebra used by SELECT. */
    public PreparedConstruct prepareConstruct(QueryRequest request, QueryBudget budget) {
        budget.check();
        if (dataset == null) throw new UnsupportedOperationException("Attach an RDF dataset to execute CONSTRUCT");
        if (request.text().length() > 65_536) throw new IllegalArgumentException("Query text exceeds 65536 characters");
        try (var permit = admission.acquire(budget::check)) {
            var construction = new SparqlFrontend().parseConstruct(request);
            var syntax = QueryTemplate.of(construction.input());
            var version = dataset.planningVersion(syntax.rdfPatterns());
            var compiled = new SelectCompiler().compile(syntax.parsed(), dataset, PlannerOptions.defaults(budget.memoryBytes()), budget);
            budget.check(); requireStablePlanningVersion(version, dataset.planningVersion(syntax.rdfPatterns()));
            return new PreparedConstruct(compiled, construction.template());
        }
    }
    public io.euphorya.runtime.ConstructExecution construct(QueryRequest request, QueryBudget budget) {
        return prepareConstruct(request, budget).execute(budget);
    }
    /** Cypher MATCH … RETURN entity variables as a graph, with all returned edge endpoints included. */
    public PreparedPropertyGraph prepareGraph(QueryRequest request, QueryBudget budget) {
        budget.check();
        if (request.text().length() > 65_536) throw new IllegalArgumentException("Query text exceeds 65536 characters");
        new PropertyGraphConstruction(template(request, budget).parsed());
        return new PreparedPropertyGraph(prepareCypher(request, budget));
    }
    public io.euphorya.runtime.PropertyGraphResult queryGraph(QueryRequest request, QueryBudget budget) {
        return prepareGraph(request, budget).execute(budget);
    }
    private QueryTemplate template(QueryRequest request, QueryBudget budget) {
        var result = templates.get(request, () -> {
            var parsed = QueryTemplate.of(parse(request));
            budget.check(); return parsed;
        }, budget::check);
        budget.check(); return result;
    }
    /** Source-independent parsed syntax; bounded separately from physical plans. */
    public CacheStats templateCacheStats() {
        var stats = templates.stats(); return new CacheStats(stats.size(), stats.hits(), stats.misses());
    }
    public record CacheStats(int entries, long hits, long misses) {}
    public CacheStats cacheStats() {
        var stats = cache.stats(); return new CacheStats(stats.size(), stats.hits(), stats.misses());
    }
    /** Cypher plans reuse their immutable source-scoped structure; each execution gets fresh state. */
    public CacheStats cypherCacheStats() {
        var stats = cypherCache.stats(); return new CacheStats(stats.size(), stats.hits(), stats.misses());
    }
    /** Shared compilation pressure; cache hits do not consume admission capacity. */
    public record PreparationStats(int active, int waiting, int peakActive, int peakWaiting,
                                   long admitted, long rejected, long abandoned) {}
    public PreparationStats preparationStats() {
        var stats = admission.stats();
        return new PreparationStats(stats.active(), stats.waiting(), stats.peakActive(), stats.peakWaiting(),
                stats.admitted(), stats.rejected(), stats.abandoned());
    }
    public enum CacheKind { TEMPLATE, SPARQL, CYPHER }
    /** Lifetime work counters; started includes failed compilations, reuse excludes immediate cache hits. */
    public record CacheCompilation(long started, long reusedAfterAdmission) {}
    private static CacheCompilation compilation(PreparedQueryCache.CompilationStats stats) {
        return new CacheCompilation(stats.started(), stats.reusedAfterAdmission());
    }
    public Map<CacheKind, CacheCompilation> compilationStats() {
        return Map.of(CacheKind.TEMPLATE, compilation(templates.compilationStats()),
                CacheKind.SPARQL, compilation(cache.compilationStats()),
                CacheKind.CYPHER, compilation(cypherCache.compilationStats()));
    }
    public record CacheRetention(int entries, long estimatedBytes, long peakEstimatedBytes, long evictions,
                                 long bypasses, long maxBytes, long maxEntryBytes) {}
    private static CacheRetention retention(PreparedQueryCache.Stats stats, PlanCachePolicy.Limit limit) {
        return new CacheRetention(stats.size(), stats.estimatedBytes(), stats.peakEstimatedBytes(), stats.evictions(),
                stats.bypasses(), limit.maxBytes(), limit.maxEntryBytes());
    }
    public Map<CacheKind, CacheRetention> cacheRetention() {
        return Map.of(CacheKind.TEMPLATE, retention(templates.stats(), cachePolicy.templates()),
                CacheKind.SPARQL, retention(cache.stats(), cachePolicy.sparql()),
                CacheKind.CYPHER, retention(cypherCache.stats(), cachePolicy.cypher()));
    }
    /** Release cached references; caller-held prepared plans remain executable. Counters retain history. */
    public void clearPlanCaches() { templates.clear(); cache.clear(); cypherCache.clear(); }
    private static void requireStablePlanningVersion(PlanningVersion expected, PlanningVersion actual) {
        if (!expected.equals(actual))
            throw new IllegalStateException("Source planning metadata changed during compilation; retry preparation");
    }
    public PreparedCypher prepareCypher(QueryRequest request, QueryBudget budget) {
        budget.check();
        if(graph==null)throw new UnsupportedOperationException("Attach a property graph source for Cypher execution");
        if(request.text().length()>65_536)throw new IllegalArgumentException("Query text exceeds 65536 characters");
        var template = template(request, budget);
        var version = graph.planningVersion(template.graphPatterns());
        var result = cypherCache.get(new CypherKey(request, version), () -> {
            var plan = new GraphPlanner().plan(template.parsed(), graph);
            budget.check();
            requireStablePlanningVersion(version, graph.planningVersion(template.graphPatterns()));
            return new PreparedCypher(plan, graph);
        }, () -> {
            budget.check(); requireStablePlanningVersion(version, graph.planningVersion(template.graphPatterns()));
        });
        budget.check(); return result;
    }
    /** Explicit complete-result materialization; oversize/busy builds fail without publishing partial rows.
     * Reuse is scoped to verified source data versions, independent of adaptive planning metadata.
     */
    public MaterializedResult materialize(QueryRequest request, MaterializedQueryCache results, QueryBudget budget) {
        budget.check();
        if (request.text().length() > 65_536) throw new IllegalArgumentException("Query text exceeds 65536 characters");
        var syntax = template(request, budget);
        java.util.function.Supplier<java.util.Optional<io.euphorya.source.DataVersion>> identity;
        if (request.language() == QueryLanguage.SPARQL_11) {
            if (dataset == null || !request.graph().equals(dataset.name())) throw new IllegalArgumentException("Unknown RDF dataset");
            identity = () -> dataset.dataVersion(syntax.rdfPatterns());
        } else {
            if (graph == null || !request.graph().equals(graph.name())) throw new IllegalArgumentException("Unknown property graph");
            identity = () -> graph.dataVersion(syntax.graphPatterns());
        }
        var version = identity.get().orElseThrow(() -> new UnsupportedOperationException("Source cannot verify result freshness"));
        Runnable validate = () -> {
            if (!java.util.Optional.of(version).equals(identity.get())) throw new IllegalStateException("Source data changed; rematerialize the query");
        };
        return results.acquire(request, version, syntax.outputVariables(), () -> query(request, budget), validate, budget);
    }
    public QueryExecution query(QueryRequest request, QueryBudget budget) {
        if(request.language()==QueryLanguage.OPENCYPHER_9)return prepareCypher(request,budget).execute(budget);
        return prepare(request, budget).execute(budget);
    }
    public CloseableIterator<Binding> query(String query, String baseIri, QueryBudget budget) {
        var execution = query(QueryRequest.sparql(query, baseIri), budget);
        return new CloseableIterator<>() {
            @Override public boolean hasNext() { return execution.hasNext(); }
            @Override public Binding next() {
                var terms = new java.util.HashMap<String,Term>();
                execution.next().values().forEach((k,v) -> terms.put(k,(Term)v)); return new Binding(terms);
            }
            @Override public void close() { execution.close(); }
        };
    }
}
