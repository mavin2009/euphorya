package io.euphorya.runtime.internal.graph;
import io.euphorya.runtime.internal.support.PullCursor;
import io.euphorya.runtime.internal.support.MemoryAccount;
import io.euphorya.runtime.*;
import io.euphorya.algebra.*;
import io.euphorya.model.*;
import io.euphorya.source.*;
import io.euphorya.planner.GraphPlan;
import java.util.*;
/** Separate Cypher execution semantics: handles, null properties, adjacency and parallel edge bags. */
public final class GraphOperators {
    public QueryExecution execute(GraphPlan plan,PropertyGraphSource source,QueryBudget budget) {
        budget.check();if(!plan.graph().equals(source.name()))throw new IllegalArgumentException("Graph scope mismatch");
        var metrics=new QueryMetrics();var memory=new MemoryAccount(budget.memoryBytes(),metrics);
        var cursor=new PullCursor(budget) {
            CloseableIterator<PropertyGraphSource.Node> seeds;CloseableIterator<PropertyGraphSource.Edge> edges;
            PropertyGraphSource.Node anchor;final Set<QueryRow> seen=new HashSet<>();long bytes,skip=plan.offset(),remaining=plan.limit();
            protected QueryRow fetch() {
                if(remaining==0)return null;
                if(seeds==null)seeds=source.nodes(plan.labels().get(plan.anchor()),budget,metrics);
                while(true){budget.check();var nodes=new HashMap<String,PropertyGraphSource.Node>();var relationships=new HashMap<String,PropertyGraphSource.Edge>();
                    if(plan.pattern().relationships().isEmpty()) {if(!seeds.hasNext())return null;var node=seeds.next();if(!node.id().graph().equals(plan.graph())||!node.labels().containsAll(plan.labels().get(plan.anchor())))continue;nodes.put(plan.anchor(),node);}
                    else {
                        var pattern=plan.pattern().relationships().getFirst();boolean fromLeft=plan.anchor().equals(pattern.left());
                        if(edges==null){if(!seeds.hasNext())return null;anchor=seeds.next();if(!anchor.id().graph().equals(plan.graph())||!anchor.labels().containsAll(plan.labels().get(plan.anchor())))continue;
                            edges=source.edges(anchor.id(),plan.expansionDirection(),pattern.types(),budget,metrics);}
                        if(!edges.hasNext()){edges.close();edges=null;continue;}
                        var edge=edges.next();
                        boolean connected=switch(plan.expansionDirection()){case OUTGOING->edge.start().equals(anchor.id());case INCOMING->edge.end().equals(anchor.id());case UNDIRECTED->edge.start().equals(anchor.id())||edge.end().equals(anchor.id());};
                        if(!connected||!edge.id().graph().equals(plan.graph())||!pattern.types().isEmpty()&&!pattern.types().contains(edge.type()))continue;
                        var otherId=edge.start().equals(anchor.id())?edge.end():edge.start();
                        var other=source.node(otherId,budget,metrics).orElseThrow(()->new IllegalStateException("Mapped relationship endpoint is missing"));
                        String otherVariable=fromLeft?pattern.right():pattern.left();
                        if(!other.labels().containsAll(plan.labels().get(otherVariable)))continue;
                        if(otherVariable.equals(plan.anchor())&&!other.id().equals(anchor.id()))continue;
                        nodes.put(plan.anchor(),anchor);nodes.put(otherVariable,other);pattern.variable().ifPresent(v->relationships.put(v,edge));
                    }
                    var values=new LinkedHashMap<String,QueryValue>();for(var projection:plan.projections())values.put(projection.name(),evaluate(projection.expression(),nodes,relationships));
                    var row=new QueryRow(values);
                    if(plan.distinct()){if(seen.contains(row))continue;bytes+=memory.retain(row);seen.add(row);}
                    if(skip>0){skip--;continue;}remaining--;if(remaining==0)release();return row;
                }
            }
            protected void release(){try{if(edges!=null)edges.close();}finally{try{if(seeds!=null)seeds.close();}finally{edges=null;seeds=null;anchor=null;seen.clear();memory.release(bytes);bytes=0;}}}
        };
        return new QueryExecution(cursor,metrics);
    }
    private static GraphValue evaluate(GraphExpression expression,Map<String,PropertyGraphSource.Node> nodes,Map<String,PropertyGraphSource.Edge> edges) {
        if(expression instanceof GraphExpression.Variable v){if(nodes.containsKey(v.name()))return new GraphValue.Node(nodes.get(v.name()).id());if(edges.containsKey(v.name()))return new GraphValue.Relationship(edges.get(v.name()).id());throw new IllegalArgumentException("Unknown graph variable");}
        var property=(GraphExpression.Property)expression;
        if(property.owner() instanceof GraphExpression.Variable v){
            if(nodes.containsKey(v.name()))return nodes.get(v.name()).properties().getOrDefault(property.key(),GraphValue.Null.INSTANCE);
            if(edges.containsKey(v.name()))return edges.get(v.name()).properties().getOrDefault(property.key(),GraphValue.Null.INSTANCE);
        }
        var owner=evaluate(property.owner(),nodes,edges);if(owner==GraphValue.Null.INSTANCE)return owner;
        if(owner instanceof GraphValue.Dictionary d)return d.values().getOrDefault(property.key(),GraphValue.Null.INSTANCE);
        throw new IllegalArgumentException("Property access requires an entity or dictionary");
    }
}
