package io.euphorya.federation;
import io.euphorya.federation.internal.mapping.MappingValues;

import io.euphorya.algebra.GraphScope;
import io.euphorya.model.*;
import io.euphorya.source.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Metadata-only direct mapping: one RDF resource and property-graph node per keyed source row. */
public final class AutoCatalog {
    private AutoCatalog() {}
    public static Builder builder(String namespace, String graph) { return new Builder(namespace, graph); }
    public record Registration(Catalog catalog, Map<FederatedSession.Table, TableSource> tables) {
        public Registration { tables = Map.copyOf(tables); }
        public FederatedSession open(QueryBudget budget) { return FederatedSession.open(catalog, tables, budget); }
    }
    private record Entry(SourceSpec source, String relation, TableSource reader, List<String> keys,
                         List<TableSource.ForeignKey> references) {}
    public static final class Builder {
        private final String namespace, graph;
        private final Map<FederatedSession.Table, Entry> entries = new LinkedHashMap<>();
        private Builder(String namespace, String graph) {
            if (!URI.create(namespace).isAbsolute() || !(namespace.endsWith("/") || namespace.endsWith(":")))
                throw new IllegalArgumentException("Absolute namespace ending in / or : required");
            if (graph == null || graph.isBlank()) throw new IllegalArgumentException("Graph name required");
            this.namespace = namespace; this.graph = graph;
        }
        public Builder add(SourceSpec source, String relation, TableSource reader) {
            return add(source, relation, reader, reader.primaryKey(), reader.foreignKeys());
        }
        /** Identity/reference overrides are metadata, never a row transformation or ingestion step. */
        public Builder add(SourceSpec source, String relation, TableSource reader, List<String> keys,
                           List<TableSource.ForeignKey> references) {
            if (relation == null || relation.isBlank()) throw new IllegalArgumentException("Relation required");
            if (keys.isEmpty() || new HashSet<>(keys).size() != keys.size() || !reader.schema().keySet().containsAll(keys))
                throw new IllegalArgumentException("Stable identity required for " + relation + ": declare key columns when no primary key/id metadata exists");
            if(!reader.schema().keySet().containsAll(reader.iriColumns())||reader.iriColumns().stream().anyMatch(c->reader.schema().get(c)!=TableSource.Type.TEXT))
                throw new IllegalArgumentException("IRI columns must be declared text columns");
            var key = new FederatedSession.Table(source.id(), relation);
            if (entries.putIfAbsent(key, new Entry(source, relation, reader, List.copyOf(keys), List.copyOf(references))) != null)
                throw new IllegalArgumentException("Duplicate table registration: " + key);
            return this;
        }
        public Registration build() {
            var sources = new LinkedHashMap<String, SourceSpec>();
            var mappings = new ArrayList<VirtualGraphMapping>();
            var tables = new LinkedHashMap<FederatedSession.Table, TableSource>();
            for (var pair : entries.entrySet()) {
                var entry = pair.getValue(); var source = entry.source();
                var previous = sources.putIfAbsent(source.id(), source);
                if (previous != null && !previous.equals(source)) throw new IllegalArgumentException("Conflicting source metadata: " + source.id());
                tables.put(pair.getKey(), entry.reader());
                String base = tableBase(namespace, source.id(), entry.relation());
                var properties = new ArrayList<GraphMapping.Property>();
                properties.add(new GraphMapping.Property(new Term.Iri("http://www.w3.org/1999/02/22-rdf-syntax-ns#type"),
                        new GraphMapping.TermMap.Constant(new Term.Iri(base + "type"))));
                var graphProperties = new TreeMap<String, String>();
                entry.reader().schema().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(column -> {
                    graphProperties.put(column.getKey(), column.getKey());
                    properties.add(new GraphMapping.Property(predicate(namespace, source.id(), entry.relation(), column.getKey()),
                            entry.reader().iriColumns().contains(column.getKey())?new GraphMapping.TermMap.IriColumn(column.getKey()):
                            new GraphMapping.TermMap.LiteralColumn(column.getKey(), datatype(column.getValue()), Optional.empty())));
                });
                var referenceNames = new HashSet<String>();
                for (var reference : entry.references()) {
                    if (!referenceNames.add(reference.name())) throw new IllegalArgumentException("Duplicate reference name");
                    var target = entries.get(new FederatedSession.Table(source.id(), reference.targetRelation()));
                    if (target == null) throw new IllegalArgumentException("Register referenced relation: " + reference.targetRelation());
                    if (new HashSet<>(reference.targetColumns()).size() != reference.targetColumns().size()
                            || !Set.copyOf(reference.targetColumns()).equals(Set.copyOf(target.keys())))
                        throw new IllegalArgumentException("References must address the target primary key");
                    var ordered = target.keys().stream().map(k -> reference.columns().get(reference.targetColumns().indexOf(k))).toList();
                    for (int i = 0; i < ordered.size(); i++) {
                        if (entry.reader().schema().get(ordered.get(i)) != target.reader().schema().get(target.keys().get(i)))
                            throw new IllegalArgumentException("Foreign key type/column mismatch: " + reference.name());
                    }
                    String targetBase = tableBase(namespace, source.id(), target.relation());
                    properties.add(new GraphMapping.Property(new Term.Iri(base + "ref/" + component(reference.name())),
                            new GraphMapping.TermMap.KeyIri(targetBase + "row/", ordered)));
                    mappings.add(new PropertyGraphMapping.Relationships(base + "ref/" + component(reference.name()), source.id(), entry.relation(), graph,
                            entry.keys(), reference.name(), new PropertyGraphMapping.Endpoint(base + "nodes", entry.keys()),
                            new PropertyGraphMapping.Endpoint(targetBase + "nodes", ordered), Map.of()));
                }
                mappings.add(new GraphMapping(base + "rdf", source.id(), entry.relation(), new GraphScope.Default(),
                        new GraphMapping.TermMap.KeyIri(base + "row/", entry.keys()), properties, entry.keys()));
                mappings.add(new PropertyGraphMapping.Nodes(base + "nodes", source.id(), entry.relation(), graph,
                        entry.keys(), Set.of(entry.relation()), graphProperties));
            }
            return new Registration(new Catalog(1, sources, mappings), tables);
        }
    }
    public static Term.Iri predicate(String namespace, String source, String relation, String column) {
        return new Term.Iri(tableBase(namespace, source, relation) + "column/" + component(column));
    }
    public static Term.Iri rowIri(String namespace, String source, String relation, List<GraphValue> keys) {
        if (keys.isEmpty() || keys.stream().anyMatch(v -> v == GraphValue.Null.INSTANCE)) throw new IllegalArgumentException("Non-null row identity required");
        return new Term.Iri(tableBase(namespace, source, relation) + "row/" + MappingValues.local("row", keys));
    }
    private static String tableBase(String namespace, String source, String relation) { return namespace + component(source) + "/" + component(relation) + "/"; }
    private static String component(String text) { return URLEncoder.encode(text, StandardCharsets.UTF_8).replace("+", "%20").replace("*", "%2A").replace("%7E", "~"); }
    private static Term.Iri datatype(TableSource.Type type) {
        return new Term.Iri("http://www.w3.org/2001/XMLSchema#" + switch (type) {
            case DECIMAL -> "decimal";case TEXT -> "string"; case INTEGER -> "long"; case FLOATING -> "double"; case BOOLEAN -> "boolean";
        });
    }
}
