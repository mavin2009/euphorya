package io.euphorya.federation.internal.graph;
import io.euphorya.federation.internal.mapping.MappingValues;
import io.euphorya.source.support.SourceCursor;
import io.euphorya.federation.*;
import io.euphorya.source.*;
import io.euphorya.model.*;
import io.euphorya.algebra.PropertyPattern.Direction;
import io.euphorya.algebra.PropertyPattern;
import java.util.*;
import static io.euphorya.source.QueryMetrics.Counter.*;
/** Property-graph identity and adjacency over live table snapshots, with exact local checks. */
public final class VirtualPropertyGraph implements PropertyGraphSource {
    private final String name,version=UUID.randomUUID().toString();
    private final Map<String,PropertyGraphMapping.Nodes> nodes=new LinkedHashMap<>();
    private final List<PropertyGraphMapping.Relationships> edges=new ArrayList<>();
    private final Map<FederatedSession.Table,TableSource.Snapshot> tables;
    private final List<TableSource.Snapshot> planningSources;
    public VirtualPropertyGraph(String name,Catalog catalog,Map<FederatedSession.Table,TableSource.Snapshot> tables){
        this.name=name;this.tables=tables;
        for(var m:catalog.mappings())if(m instanceof PropertyGraphMapping p && p.graph().equals(name)) {
            var required=new HashSet<>(p.identityColumns());
            if(p instanceof PropertyGraphMapping.Nodes n){nodes.put(n.id(),n);required.addAll(n.properties().values());}
            if(p instanceof PropertyGraphMapping.Relationships e){edges.add(e);required.addAll(e.properties().values());required.addAll(e.start().keyColumns());required.addAll(e.end().keyColumns());}
            if(!table(p).schema().keySet().containsAll(required))throw new IllegalArgumentException("Unknown property mapping column");
        }
        var seen = Collections.newSetFromMap(new IdentityHashMap<TableSource.Snapshot, Boolean>());
        planningSources = java.util.stream.Stream.concat(nodes.values().stream(), edges.stream())
                .map(this::table).filter(seen::add).toList();
    }
    private TableSource.Snapshot table(VirtualGraphMapping m){return tables.get(new FederatedSession.Table(m.sourceId(),m.relation()));}
    public String name(){return name;}public String version(){return version;}
    public PlanningVersion planningVersion() {
        return new PlanningVersion(version, 0, planningSources.stream().map(TableSource.Snapshot::planningVersion).toList());
    }
    public PlanningVersion planningVersion(List<PropertyPattern> patterns) {
        var selected = selected(patterns);
        return new PlanningVersion(version, 0, planningSources.stream().filter(selected::contains)
                .map(TableSource.Snapshot::planningVersion).toList());
    }
    private Set<TableSource.Snapshot> selected(List<PropertyPattern> patterns) {
        var selected = Collections.newSetFromMap(new IdentityHashMap<TableSource.Snapshot, Boolean>());
        for (var pattern : patterns) {
            var labels = new LinkedHashMap<String, Set<String>>();
            pattern.nodes().forEach(node -> labels.computeIfAbsent(node.variable(), ignored -> new HashSet<>()).addAll(node.labels()));
            // Include every seed the planner may choose, not just the current cheapest anchor.
            nodes.values().stream().filter(node -> labels.values().stream().anyMatch(node.labels()::containsAll))
                    .forEach(node -> selected.add(table(node)));
            for (var edge : edges) {
                if (pattern.relationships().stream().noneMatch(rel -> rel.types().isEmpty() || rel.types().contains(edge.type()))) continue;
                selected.add(table(edge));
                // Runtime loads endpoints before applying their label checks. Include both directions.
                selected.add(table(nodes.get(edge.start().nodeMappingId())));
                selected.add(table(nodes.get(edge.end().nodeMappingId())));
            }
        }
        return selected;
    }
    public Optional<DataVersion> dataVersion(List<PropertyPattern> patterns) {
        var dependencies = new ArrayList<DataVersion>(); var selected = selected(patterns);
        for (var table : planningSources) if (selected.contains(table)) {
            var value = table.dataVersion(); if (value.isEmpty()) return Optional.empty(); dependencies.add(value.get());
        }
        return Optional.of(new DataVersion(version, dependencies));
    }
    public long estimateNodes(Set<String> labels){return nodes.values().stream().filter(n->n.labels().containsAll(labels)).mapToLong(n->table(n).estimatedRows()).sum();}
    private GraphValue.EntityId id(String mapping,List<String> columns,Map<String,GraphValue> row){return new GraphValue.EntityId(name,MappingValues.local(mapping,MappingValues.keys(columns,row)));}
    private Map<String,GraphValue> properties(Map<String,String> mapping,Map<String,GraphValue> row){var result=new HashMap<String,GraphValue>();mapping.forEach((k,v)->result.put(k,row.getOrDefault(v,GraphValue.Null.INSTANCE)));return result;}
    private Node node(PropertyGraphMapping.Nodes m,Map<String,GraphValue> row){return new Node(id(m.id(),m.identityColumns(),row),m.labels(),properties(m.properties(),row));}
    private Set<String> columns(PropertyGraphMapping.Nodes m){var required=new HashSet<>(m.identityColumns());required.addAll(m.properties().values());return required;}
    public CloseableIterator<Node> nodes(Set<String> labels,QueryBudget budget,QueryMetrics metrics){
        var mappings=nodes.values().stream().filter(n->n.labels().containsAll(labels)).iterator();metrics.increment(NODE_SCANS);
        return new SourceCursor<Node>(budget,metrics){CloseableIterator<Map<String,GraphValue>> rows;PropertyGraphMapping.Nodes current;final Set<GraphValue.EntityId> seen=new HashSet<>();long bytes;
            protected Node fetch(){while(true){budget.check();if(rows==null){if(!mappings.hasNext())return null;current=mappings.next();rows=table(current).scan(columns(current),Map.of(),budget,metrics);}
                if(!rows.hasNext()){rows.close();rows=null;continue;}var node=node(current,rows.next());
                if(seen.contains(node.id()))throw new IllegalStateException("Duplicate mapped node identity");long charge=128L+2L*node.id().local().length();
                if(charge>budget.memoryBytes()-metrics.retainedBytes())throw new IllegalStateException("Identity validation budget exceeded");metrics.retainedBytes(metrics.retainedBytes()+charge);bytes+=charge;seen.add(node.id());return node;}}
            protected void release(){try{if(rows!=null)rows.close();}finally{seen.clear();metrics.retainedBytes(metrics.retainedBytes()-bytes);bytes=0;}}};
    }
    public Optional<Node> node(GraphValue.EntityId id,QueryBudget budget,QueryMetrics metrics){
        budget.check();if(!id.graph().equals(name))return Optional.empty();var key=MappingValues.decode(id.local());var mapping=nodes.get(key.mapping());if(mapping==null)return Optional.empty();
        if(key.keys().size()!=mapping.identityColumns().size())throw new IllegalArgumentException("Wrong key arity");var bound=new HashMap<String,GraphValue>();for(int i=0;i<key.keys().size();i++)bound.put(mapping.identityColumns().get(i),key.keys().get(i));
        try(var rows=table(mapping).scan(columns(mapping),bound,budget,metrics)){if(!rows.hasNext())return Optional.empty();var result=node(mapping,rows.next());if(rows.hasNext())throw new IllegalStateException("Duplicate mapped node identity");return Optional.of(result);}
    }
    private record Probe(PropertyGraphMapping.Relationships mapping,PropertyGraphMapping.Endpoint endpoint,boolean reverse){}
    public CloseableIterator<Edge> edges(GraphValue.EntityId anchor,Direction direction,Set<String> types,QueryBudget budget,QueryMetrics metrics){
        var key=MappingValues.decode(anchor.local());var probes=new ArrayList<Probe>();
        for(var edge:edges)if(types.isEmpty()||types.contains(edge.type())){
            if(direction!=Direction.INCOMING&&edge.start().nodeMappingId().equals(key.mapping()))probes.add(new Probe(edge,edge.start(),false));
            if(direction!=Direction.OUTGOING&&edge.end().nodeMappingId().equals(key.mapping()))probes.add(new Probe(edge,edge.end(),true));}
        var iterator=probes.iterator();metrics.increment(EDGE_LOOKUPS);
        return new SourceCursor<Edge>(budget,metrics){CloseableIterator<Map<String,GraphValue>> rows;Probe current;final Set<GraphValue.EntityId> seen=new HashSet<>();long bytes;
            protected Edge fetch(){while(true){budget.check();if(rows==null){if(!iterator.hasNext())return null;current=iterator.next();var m=current.mapping();var required=new HashSet<>(m.identityColumns());required.addAll(m.properties().values());required.addAll(m.start().keyColumns());required.addAll(m.end().keyColumns());
                    var bound=new HashMap<String,GraphValue>();for(int i=0;i<key.keys().size();i++)bound.put(current.endpoint().keyColumns().get(i),key.keys().get(i));rows=table(m).scan(required,bound,budget,metrics);}
                if(!rows.hasNext()){rows.close();rows=null;continue;}var row=rows.next();var m=current.mapping();
                if(java.util.stream.Stream.concat(m.start().keyColumns().stream(),m.end().keyColumns().stream())
                        .anyMatch(c->row.get(c)==null||row.get(c)==GraphValue.Null.INSTANCE))continue;
                var start=id(m.start().nodeMappingId(),m.start().keyColumns(),row);var end=id(m.end().nodeMappingId(),m.end().keyColumns(),row);
                if(current.reverse()&&direction==Direction.UNDIRECTED&&start.equals(anchor))continue;
                var edge=new Edge(id(m.id(),m.identityColumns(),row),start,end,m.type(),properties(m.properties(),row));
                if(seen.contains(edge.id()))throw new IllegalStateException("Duplicate mapped relationship identity");long charge=128L+2L*edge.id().local().length();
                if(charge>budget.memoryBytes()-metrics.retainedBytes())throw new IllegalStateException("Identity validation budget exceeded");metrics.retainedBytes(metrics.retainedBytes()+charge);bytes+=charge;seen.add(edge.id());return edge;}}
            protected void release(){try{if(rows!=null)rows.close();}finally{seen.clear();metrics.retainedBytes(metrics.retainedBytes()-bytes);bytes=0;}}};
    }
}
