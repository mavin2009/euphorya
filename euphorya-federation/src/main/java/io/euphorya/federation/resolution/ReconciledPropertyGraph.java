package io.euphorya.federation.resolution;

import io.euphorya.algebra.PropertyPattern.Direction;
import io.euphorya.model.*;
import io.euphorya.source.*;
import io.euphorya.source.support.SourceCursor;
import java.util.*;

/** Queryable read-only projection of a staging result. Roles remain on occurrence nodes;
 * every accepted occurrence has one REFERS_TO edge to the canonical entity.
 */
public final class ReconciledPropertyGraph implements PropertyGraphSource {
    private final String name;private final String version=UUID.randomUUID().toString();
    private final Map<GraphValue.EntityId,Node> nodes=new LinkedHashMap<>();
    private final Map<String,List<Node>> labels=new HashMap<>();
    private final Map<GraphValue.EntityId,List<Edge>> adjacency=new HashMap<>();
    public ReconciledPropertyGraph(String name,ReconciliationResult result,QueryBudget budget){
        if(name==null||name.isBlank())throw new IllegalArgumentException("Graph name required");
        this.name=name;long retained=0;
        for(var entity:result.entities()){
            budget.check();var properties=Map.<String,GraphValue>of("iri",text(entity.id().value()),"type",text(entity.evidence().type().value()));
            retained=charge(retained,properties,budget);var id=id(entity.id().value());add(new Node(id,Set.of("Entity"),properties));
        }
        for(var d:result.decisions()) {
            budget.check();var m=d.mention();var properties=Map.<String,GraphValue>of("text",text(m.text()),"role",text(m.role()),"status",text(d.status().name()),"source",text(m.source().value()),"location",text(m.location()));
            retained=charge(retained,properties,budget);var mention=id(m.id().value());add(new Node(mention,Set.of("Mention"),properties));
            if(d.entity().isPresent()){
                var target=id(d.entity().get().value());var edge=new Edge(id("edge:"+m.id().value()),mention,target,"REFERS_TO",Map.of("role",text(m.role())));
                retained=charge(retained,edge.properties(),budget);
                adjacency.computeIfAbsent(mention,k->new ArrayList<>()).add(edge);adjacency.computeIfAbsent(target,k->new ArrayList<>()).add(edge);
            }
        }
    }
    private void add(Node node){nodes.put(node.id(),node);node.labels().forEach(label->labels.computeIfAbsent(label,k->new ArrayList<>()).add(node));}
    private static long charge(long used,Map<String,GraphValue> properties,QueryBudget budget){
        var row=new HashMap<String,QueryValue>();row.putAll(properties);long next=Math.addExact(used,1024+io.euphorya.source.support.RowMemory.estimate(new QueryRow(row)));
        if(next>budget.memoryBytes())throw new IllegalStateException("Reconciliation graph memory budget exceeded");return next;
    }
    private static GraphValue.Text text(String value){return new GraphValue.Text(value);}
    private GraphValue.EntityId id(String value){return new GraphValue.EntityId(name,value);}
    public String name(){return name;}public String version(){return version;}
    public long estimateNodes(Set<String> requested){return requested.isEmpty()?nodes.size():requested.size()>1?0:labels.getOrDefault(requested.iterator().next(),List.of()).size();}
    public Optional<Node> node(GraphValue.EntityId id,QueryBudget budget,QueryMetrics metrics){budget.check();return Optional.ofNullable(nodes.get(id));}
    public CloseableIterator<Node> nodes(Set<String> requested,QueryBudget budget,QueryMetrics metrics){
        // Every staged node has exactly one of the disjoint Entity/Mention labels.
        Collection<Node> candidates=requested.isEmpty()?nodes.values():requested.size()>1?List.of():labels.getOrDefault(requested.iterator().next(),List.of());
        metrics.increment(QueryMetrics.Counter.NODE_SCANS);return cursor(candidates.iterator(),budget,metrics);
    }
    public CloseableIterator<Edge> edges(GraphValue.EntityId node,Direction direction,Set<String> types,QueryBudget budget,QueryMetrics metrics){
        metrics.increment(QueryMetrics.Counter.EDGE_LOOKUPS);
        return cursor(adjacency.getOrDefault(node,List.of()).stream().filter(e->(types.isEmpty()||types.contains(e.type()))&&switch(direction){case OUTGOING->e.start().equals(node);case INCOMING->e.end().equals(node);case UNDIRECTED->true;}).iterator(),budget,metrics);
    }
    private static <T> CloseableIterator<T> cursor(Iterator<T> rows,QueryBudget budget,QueryMetrics metrics){
        return new SourceCursor<T>(budget,metrics){protected T fetch(){if(!rows.hasNext())return null;metrics.increment(QueryMetrics.Counter.EXAMINED);return rows.next();}protected void release(){}};
    }
}
