package io.euphorya.planner.internal.graph;
import io.euphorya.planner.*;
import io.euphorya.algebra.*;
import io.euphorya.source.PropertyGraphSource;
import java.util.*;
/** Metadata-only one-node/one-hop planning. Unsupported scopes fail before source I/O. */
public final class GraphPlanning {
    public GraphPlan plan(ParsedQuery query,PropertyGraphSource source) {
        if(query.language()!=QueryLanguage.OPENCYPHER_9||!query.graph().equals(source.name()))throw new IllegalArgumentException("Property graph scope mismatch");
        var root=query.plan();long offset=0,limit=Long.MAX_VALUE;boolean distinct=false;
        if(root instanceof LogicalPlan.Slice s){offset=s.offset();limit=s.limit();root=s.input();}
        if(root instanceof LogicalPlan.Distinct d){distinct=true;root=d.input();}
        if(!(root instanceof LogicalPlan.GraphProject projection)||!(projection.input() instanceof LogicalPlan.PropertyMatch match))throw new UnsupportedOperationException("Cypher execution requires MATCH/RETURN");
        var pattern=match.pattern();var labels=new LinkedHashMap<String,Set<String>>();
        for(var node:pattern.nodes())labels.computeIfAbsent(node.variable(),k->new HashSet<>()).addAll(node.labels());
        if(pattern.relationships().size()>1||pattern.relationships().isEmpty()&&labels.size()!=1)throw new UnsupportedOperationException("Cypher executor supports one node or one fixed relationship per MATCH");
        if(!pattern.relationships().isEmpty()) {
            var edge=pattern.relationships().getFirst();
            if(!new HashSet<>(List.of(edge.left(),edge.right())).containsAll(labels.keySet()))throw new UnsupportedOperationException("Disconnected MATCH is not executable yet");
        }
        String anchor=labels.keySet().stream().min(Comparator.comparingLong((String v)->source.estimateNodes(labels.get(v))).thenComparing(v->v)).orElseThrow();
        var immutable=new HashMap<String,Set<String>>();labels.forEach((k,v)->immutable.put(k,Set.copyOf(v)));
        return new GraphPlan(source.name(),pattern,anchor,immutable,projection.items(),distinct,offset,limit,source.estimateNodes(labels.get(anchor)));
    }
}
