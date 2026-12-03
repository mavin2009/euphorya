package io.euphorya.federation;

import io.euphorya.algebra.*;
import io.euphorya.model.*;
import io.euphorya.source.*;
import org.junit.jupiter.api.Test;
import java.net.URI;
import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** Metadata probes fail immediately if dependency selection attempts to read source rows. */
class PlanningDependenciesTest {
    private static QueryBudget budget() { return new QueryBudget(1L << 20, 0, Instant.now().plusSeconds(30), () -> false); }
    private static Term.Iri iri(String name) { return new Term.Iri("urn:" + name); }
    private static GraphScope named(String name) { return new GraphScope.Named(new Slot.Constant(iri(name))); }
    private static LogicalPlan.Match match(GraphScope graph, Slot predicate) {
        return new LogicalPlan.Match(graph, new Slot.Variable("s"), predicate, new Slot.Variable("o"));
    }
    private static GraphMapping mapping(String id, GraphScope graph, String predicate) {
        return new GraphMapping(id, "file", id, graph, new GraphMapping.TermMap.IriTemplate("urn:" + id + ":{id}"),
                List.of(new GraphMapping.Property(iri(predicate), new GraphMapping.TermMap.LiteralColumn("value", iri("datatype"), Optional.empty()))), List.of("id"));
    }
    private static FederatedSession open(List<VirtualGraphMapping> mappings, Map<String, Probe> probes) {
        var tables = new HashMap<FederatedSession.Table, TableSource>();
        probes.forEach((key, value) -> tables.put(new FederatedSession.Table("file", key), value));
        var spec = new SourceSpec("file", SourceSpec.Kind.CSV, URI.create("file:/metadata-only"), Map.of());
        return FederatedSession.open(new Catalog(1, Map.of("file", spec), mappings), tables, budget());
    }
    @Test void rdfSelectionUsesGraphAndPredicateAndWildcardNamedExcludesDefault() {
        var a = new Probe("a"); var b = new Probe("b"); var c = new Probe("c");
        try (var session = open(List.of(mapping("a", new GraphScope.Default(), "p"), mapping("b", named("g"), "p"),
                mapping("c", named("h"), "q")), Map.of("a", a, "b", b, "c", c))) {
            var rdf = session.rdf("default", null);
            var request = List.of(match(new GraphScope.Default(), new Slot.Constant(iri("p"))));
            var original = rdf.planningVersion(request);
            assertEquals(List.of("a"), original.dependencies().stream().map(PlanningVersion::snapshot).toList());
            b.revision++; c.revision++;
            assertEquals(original, rdf.planningVersion(request)); assertEquals(0, b.versionReads); assertEquals(0, c.versionReads);
            a.revision++; assertNotEquals(original, rdf.planningVersion(request));
            assertEquals(1, rdf.source(request.getFirst()).statistics().estimatedRows());
            assertEquals(0, b.estimateReads); assertEquals(0, c.estimateReads);
            var allNamed = List.of(match(new GraphScope.Named(new Slot.Variable("g")), new Slot.Variable("p")));
            assertEquals(List.of("b", "c"), rdf.planningVersion(allNamed).dependencies().stream().map(PlanningVersion::snapshot).toList());
            var fixed = List.of(match(named("g"), new Slot.Constant(iri("q"))));
            assertTrue(rdf.planningVersion(fixed).dependencies().isEmpty());
            assertEquals(0, rdf.source(fixed.getFirst()).statistics().estimatedRows());
        }
    }

    @Test void nativeDependencyIsPreservedForPatternsButNotForAnEmptyQuery() {
        var nativeRevision = new java.util.concurrent.atomic.AtomicInteger();
        var nativeSource = new RdfDataset() {
            public String name() { return "default"; }
            public String version() { return "native" + nativeRevision.get(); }
            public ScanSource source(LogicalPlan.Match pattern) { throw new AssertionError("Dependency selection read source"); }
        };
        try (var session = open(List.of(mapping("a", new GraphScope.Default(), "p")), Map.of("a", new Probe("a")))) {
            var rdf = session.rdf("default", nativeSource);
            var patterns = List.of(match(new GraphScope.Default(), new Slot.Constant(iri("missing"))));
            var before = rdf.planningVersion(patterns);
            assertEquals(List.of(PlanningVersion.snapshot("native0")), before.dependencies());
            nativeRevision.incrementAndGet();
            assertNotEquals(before, rdf.planningVersion(patterns));
            assertTrue(rdf.planningVersion(List.of()).dependencies().isEmpty());
        }
    }

    @Test void propertyDependenciesIncludeCandidateSeedsEdgesAndUnlabelledEndpoints() {
        var nodesA = new PropertyGraphMapping.Nodes("a", "file", "a", "g", List.of("id"), Set.of("A"), Map.of());
        var nodesB = new PropertyGraphMapping.Nodes("b", "file", "b", "g", List.of("id"), Set.of("B"), Map.of());
        var nodesC = new PropertyGraphMapping.Nodes("c", "file", "c", "g", List.of("id"), Set.of("C"), Map.of());
        var otherGraph = new PropertyGraphMapping.Nodes("d", "file", "d", "other-graph", List.of("id"), Set.of("A"), Map.of());
        var edge = new PropertyGraphMapping.Relationships("edge", "file", "edge", "g", List.of("id"), "LINK",
                new PropertyGraphMapping.Endpoint("a", List.of("id")), new PropertyGraphMapping.Endpoint("b", List.of("id")), Map.of());
        var other = new PropertyGraphMapping.Relationships("other", "file", "other", "g", List.of("id"), "OTHER",
                new PropertyGraphMapping.Endpoint("c", List.of("id")), new PropertyGraphMapping.Endpoint("c", List.of("id")), Map.of());
        var probes = new HashMap<String, Probe>();
        for (String key : List.of("a", "b", "c", "d", "edge", "other")) probes.put(key, new Probe(key));
        try (var session = open(List.of(nodesA, nodesB, nodesC, otherGraph, edge, other), probes)) {
            var graph = session.graph("g");
            var nodeOnly = new PropertyPattern(List.of(new PropertyPattern.Node("a", Set.of("A"))), List.of(), PropertyPattern.Uniqueness.RELATIONSHIP_PER_MATCH);
            var original = graph.planningVersion(List.of(nodeOnly));
            assertEquals(Set.of("a"), snapshots(original));
            probes.get("edge").revision++; assertEquals(original, graph.planningVersion(List.of(nodeOnly)));
            // B is read by node(id) even if the requested opposite label will reject it afterwards.
            for (var direction : PropertyPattern.Direction.values()) {
                var pattern = new PropertyPattern(List.of(new PropertyPattern.Node("a", Set.of("A")), new PropertyPattern.Node("x", Set.of("Missing"))),
                        List.of(new PropertyPattern.Relationship(Optional.of("r"), "a", "x", Set.of("LINK"), direction)), PropertyPattern.Uniqueness.RELATIONSHIP_PER_MATCH);
                var version = graph.planningVersion(List.of(pattern));
                assertEquals(Set.of("a", "b", "edge"), snapshots(version));
                probes.get("b").revision++; assertNotEquals(version, graph.planningVersion(List.of(pattern)));
            }
            assertEquals(0, probes.get("c").versionReads); assertEquals(0, probes.get("other").versionReads);
            var wildcard = new PropertyPattern(List.of(new PropertyPattern.Node("a", Set.of("A")), new PropertyPattern.Node("b", Set.of("B"))),
                    List.of(new PropertyPattern.Relationship(Optional.empty(), "a", "b", Set.of(), PropertyPattern.Direction.UNDIRECTED)), PropertyPattern.Uniqueness.RELATIONSHIP_PER_MATCH);
            assertEquals(Set.of("a", "b", "c", "edge", "other"), snapshots(graph.planningVersion(List.of(wildcard))));
            assertEquals(0, probes.get("d").versionReads);
        }
    }
    private static Set<String> snapshots(PlanningVersion version) {
        var result = new HashSet<String>(); version.dependencies().forEach(dependency -> result.add(dependency.snapshot())); return result;
    }
    private static final class Probe implements TableSource {
        final String name; long revision; int versionReads, estimateReads;
        Probe(String name) { this.name = name; }
        public Map<String, Type> schema() { return Map.of("id", Type.TEXT, "value", Type.TEXT); }
        public Snapshot open(QueryBudget budget) {
            return new Snapshot() {
                // Value-equal wrappers can still own different physical source lifetimes/revisions.
                @Override public boolean equals(Object other) { return other != null && other.getClass() == getClass(); }
                @Override public int hashCode() { return 1; }
                public String version() { return name; }
                public PlanningVersion planningVersion() { versionReads++; return new PlanningVersion(name, revision, List.of()); }
                public Consistency consistency() { return Consistency.FILE_GENERATION_CHECKED; }
                public Map<String, Type> schema() { return Probe.this.schema(); }
                public long estimatedRows() { estimateReads++; return 1; }
                public CloseableIterator<Map<String, GraphValue>> scan(Set<String> columns, Map<String, GraphValue> equalities, QueryBudget budget, QueryMetrics metrics) { throw new AssertionError("Dependency selection read source rows"); }
                public void close() { }
            };
        }
    }
}
