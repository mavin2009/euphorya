package io.euphorya.planner;
import io.euphorya.algebra.*;
import java.util.*;
/** Initial costed property-graph fragment: label scan, optional fixed adjacency, projection/modifiers. */
public record GraphPlan(String graph,PropertyPattern pattern,String anchor,Map<String,Set<String>> labels,
                        List<LogicalPlan.GraphProjection> projections,boolean distinct,long offset,long limit,long estimatedAnchorRows) {
    public GraphPlan {
        var copy=new HashMap<String,Set<String>>();labels.forEach((k,v)->copy.put(k,Set.copyOf(v)));labels=Map.copyOf(copy);projections=List.copyOf(projections);
        if(pattern.relationships().size()>1||!labels.containsKey(anchor)||offset<0||limit<0||estimatedAnchorRows<0)
            throw new IllegalArgumentException("Invalid or unsupported graph fragment");
    }
    public PropertyPattern.Direction expansionDirection() {
        var edge=pattern.relationships().getFirst();
        if(anchor.equals(edge.left()))return edge.direction();
        return switch(edge.direction()){case OUTGOING->PropertyPattern.Direction.INCOMING;case INCOMING->PropertyPattern.Direction.OUTGOING;case UNDIRECTED->PropertyPattern.Direction.UNDIRECTED;};
    }
    public String explain(){return "GRAPH label-scan anchor="+anchor+" labels="+new TreeSet<>(labels.get(anchor))+" estimatedRows="+estimatedAnchorRows
            +(pattern.relationships().isEmpty()?"":" -> adjacency "+expansionDirection())+" -> project"+(distinct?" -> distinct":"")+" offset="+offset+" limit="+limit;}
}
