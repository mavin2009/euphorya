package io.euphorya.graph.memory;
import io.euphorya.source.support.SourceCursor;
import io.euphorya.source.*;
import io.euphorya.model.*;
import io.euphorya.algebra.PropertyPattern.Direction;
import java.util.*;
import static io.euphorya.source.QueryMetrics.Counter.*;
/** Immutable native graph with label postings and outgoing/incoming adjacency. */
public final class MemoryPropertyGraph implements PropertyGraphSource {
    private final String name,version=UUID.randomUUID().toString();
    private final Map<GraphValue.EntityId,Node> nodes;
    private final Map<String,List<Node>> labels;
    private final Map<GraphValue.EntityId,List<Edge>> outgoing,incoming;
    public MemoryPropertyGraph(String name,Collection<Node> inputNodes,Collection<Edge> edges) {
        this.name=Objects.requireNonNull(name);var nodeMap=new LinkedHashMap<GraphValue.EntityId,Node>();var labelMap=new HashMap<String,List<Node>>();
        for(var node:inputNodes){if(!node.id().graph().equals(name)||nodeMap.putIfAbsent(node.id(),node)!=null)throw new IllegalArgumentException("Duplicate/wrong-scope node");for(String label:node.labels())labelMap.computeIfAbsent(label,k->new ArrayList<>()).add(node);}
        var ids=new HashSet<GraphValue.EntityId>();var out=new HashMap<GraphValue.EntityId,List<Edge>>();var in=new HashMap<GraphValue.EntityId,List<Edge>>();
        for(var edge:edges){if(!ids.add(edge.id())||!edge.id().graph().equals(name)||!nodeMap.containsKey(edge.start())||!nodeMap.containsKey(edge.end()))throw new IllegalArgumentException("Invalid edge identity/endpoints");out.computeIfAbsent(edge.start(),k->new ArrayList<>()).add(edge);in.computeIfAbsent(edge.end(),k->new ArrayList<>()).add(edge);}
        nodes=Collections.unmodifiableMap(nodeMap);labels=freeze(labelMap);outgoing=freeze(out);incoming=freeze(in);
    }
    private static <K,V> Map<K,List<V>> freeze(Map<K,List<V>> input){input.replaceAll((k,v)->List.copyOf(v));return Map.copyOf(input);}
    public Optional<DataVersion> dataVersion(List<io.euphorya.algebra.PropertyPattern> patterns) { return Optional.of(DataVersion.snapshot(version)); }
    public String name(){return name;}public String version(){return version;}
    private Collection<Node> candidates(Set<String> required){Collection<Node> result=nodes.values();for(String label:required){var found=labels.getOrDefault(label,List.of());if(found.size()<result.size())result=found;}return result;}
    public long estimateNodes(Set<String> required){return candidates(required).size();}
    public CloseableIterator<Node> nodes(Set<String> required,QueryBudget budget,QueryMetrics metrics){var labels=Set.copyOf(required);var iterator=candidates(labels).iterator();metrics.increment(NODE_SCANS);
        return new SourceCursor<Node>(budget,metrics){protected Node fetch(){while(iterator.hasNext()){budget.check();var node=iterator.next();metrics.increment(EXAMINED);if(node.labels().containsAll(labels))return node;}return null;}protected void release(){}};}
    public Optional<Node> node(GraphValue.EntityId id,QueryBudget budget,QueryMetrics metrics){budget.check();return Optional.ofNullable(nodes.get(id));}
    public CloseableIterator<Edge> edges(GraphValue.EntityId id,Direction direction,Set<String> types,QueryBudget budget,QueryMetrics metrics){
        var out=direction==Direction.INCOMING?List.<Edge>of():outgoing.getOrDefault(id,List.of());
        var in=direction==Direction.OUTGOING?List.<Edge>of():incoming.getOrDefault(id,List.of());var wanted=Set.copyOf(types);
        var iterator=java.util.stream.Stream.concat(out.stream(),in.stream().filter(e->direction!=Direction.UNDIRECTED||!e.start().equals(id))).iterator();metrics.increment(EDGE_LOOKUPS);
        return new SourceCursor<Edge>(budget,metrics){protected Edge fetch(){while(iterator.hasNext()){budget.check();var edge=iterator.next();metrics.increment(EXAMINED);if(wanted.isEmpty()||wanted.contains(edge.type()))return edge;}return null;}protected void release(){}};
    }
}
