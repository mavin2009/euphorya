package io.euphorya.integration.graph;
import io.euphorya.engine.*;
import io.euphorya.graph.memory.MemoryPropertyGraph;
import io.euphorya.model.*;
import io.euphorya.source.*;
import io.euphorya.algebra.*;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.jupiter.api.Assertions.*;
import static io.euphorya.source.QueryMetrics.Counter.*;
class NativeGraphIT {
    static QueryBudget budget(){return new QueryBudget(8L<<20,0,Instant.now().plusSeconds(30),()->false);}
    static GraphValue.EntityId id(String name){return new GraphValue.EntityId("g",name);}
    static EuphoryaEngine engine(){
        var nodes=new ArrayList<PropertyGraphSource.Node>();
        for(int i=0;i<1000;i++)nodes.add(new PropertyGraphSource.Node(id("n"+i),i==0?Set.of("Person","Selected"):Set.of("Person"),Map.of("name",new GraphValue.Text("N"+i))));
        var edges=List.of(new PropertyGraphSource.Edge(id("e1"),id("n1"),id("n0"),"KNOWS",Map.of()),
                new PropertyGraphSource.Edge(id("e2"),id("n1"),id("n0"),"KNOWS",Map.of()),
                new PropertyGraphSource.Edge(id("self"),id("n0"),id("n0"),"KNOWS",Map.of()));
        return new EuphoryaEngine(null,new MemoryPropertyGraph("g",nodes,edges));
    }
    @Test void returnedRelationshipsAssembleDetachedGraphWithoutRescanning() {
        var engine = engine();
        var request = QueryRequest.cypher("MATCH (a:Person)-[r:KNOWS]->(b:Selected) RETURN r AS relationship", "g");
        var graph = engine.queryGraph(request, budget());
        assertEquals(2, graph.nodes().size()); assertEquals(3, graph.edges().size());
        assertTrue(graph.nodes().stream().allMatch(n -> n.properties().containsKey("name")));
        assertEquals(1, graph.metrics().count(EDGE_LOOKUPS)); assertEquals(4, graph.metrics().count(EXAMINED));
        assertEquals(3, graph.metrics().count(CONSTRUCTED_EDGES)); assertEquals(2, graph.metrics().count(CONSTRUCTED_NODES));
        assertEquals(0, graph.metrics().retainedBytes());
        assertEquals(graph.metrics().count(CURSORS_OPENED), graph.metrics().count(CURSORS_CLOSED));
        assertEquals(3, engine.queryGraph(request, budget()).edges().size());
        var nodes = engine.queryGraph(QueryRequest.cypher("MATCH (a:Person)-[r:KNOWS]->(b:Selected) RETURN b", "g"), budget());
        assertEquals(1, nodes.nodes().size()); assertTrue(nodes.edges().isEmpty());
        assertEquals("n0", nodes.nodes().getFirst().id().local());
    }
    @Test void graphResultsHonorSlicesAndRejectScalarsBeforeOpeningSources() {
        var engine = engine();
        var one = engine.queryGraph(QueryRequest.cypher("MATCH (a:Person)-[r:KNOWS]->(b:Selected) RETURN r SKIP 1 LIMIT 1", "g"), budget());
        assertEquals(1, one.edges().size());
        var empty = engine.queryGraph(QueryRequest.cypher("MATCH (n:Person) RETURN n LIMIT 0", "g"), budget());
        assertTrue(empty.nodes().isEmpty()); assertEquals(0, empty.metrics().count(CURSORS_OPENED));
        assertThrows(IllegalArgumentException.class, () -> engine.prepareGraph(QueryRequest.cypher("MATCH (n) RETURN n.name", "g"), budget()));
        var prepared = engine.prepareGraph(QueryRequest.cypher("MATCH (n) RETURN n", "g"), budget());
        assertThrows(IllegalStateException.class, () -> prepared.execute(new QueryBudget(1, 0, Instant.now().plusSeconds(30), () -> false)));
        assertEquals(1000, prepared.execute(budget()).nodes().size());
        assertThrows(IllegalStateException.class, () -> prepared.execute(new QueryBudget(8L << 20, 0, Instant.now().plusSeconds(30), () -> true)));
    }
    @Test void nativeCypherChoosesSelectiveEndAndKeepsParallelRelationships(){
        var engine=engine();var request=QueryRequest.cypher("MATCH (a:Person)-[r:KNOWS]->(b:Selected) RETURN a.name AS name, r, b.missing AS missing","g");
        var prepared=engine.prepareCypher(request,budget());assertEquals("b",prepared.plan().anchor());assertEquals(1,prepared.plan().estimatedAnchorRows());
        try(var execution=prepared.execute(budget())){var rows=new ArrayList<QueryRow>();execution.forEachRemaining(rows::add);
            assertEquals(3,rows.size());assertEquals(3,rows.stream().map(r->r.values().get("r")).distinct().count());
            assertTrue(rows.stream().allMatch(r->r.values().get("missing")==GraphValue.Null.INSTANCE));
            assertEquals(4,execution.metrics().count(EXAMINED));assertEquals(1,execution.metrics().count(EDGE_LOOKUPS));
            assertEquals(execution.metrics().count(CURSORS_OPENED),execution.metrics().count(CURSORS_CLOSED));}
    }
    @Test void distinctSelfLoopsUndirectedAndSlicesExecuteFromQueryText(){
        var engine=engine();
        for(var entry:Map.of("MATCH (a:Person)-[r:KNOWS]->(b:Selected) RETURN DISTINCT a.name AS name",2,
                "MATCH (a:Selected)-[r:KNOWS]-(b:Person) RETURN r",3,
                "MATCH (a:Selected)-[r:KNOWS]->(a) RETURN r",1,
                "MATCH (a:Person) RETURN a.name AS name SKIP 2 LIMIT 3",3).entrySet()) {
            try(var execution=engine.query(QueryRequest.cypher(entry.getKey(),"g"),budget())){var rows=new ArrayList<QueryRow>();execution.forEachRemaining(rows::add);assertEquals(entry.getValue(),rows.size());assertEquals(0,execution.metrics().retainedBytes());}
        }
        try(var execution=engine.query(QueryRequest.cypher("MATCH (n:Person) RETURN n LIMIT 0","g"),budget())){assertFalse(execution.hasNext());assertEquals(0,execution.metrics().count(CURSORS_OPENED));}
    }
    @Test void cancellationBudgetAndUnsupportedMultiHopFailExplicitly(){
        var engine=engine();var cancel=new AtomicBoolean();var b=new QueryBudget(1024,0,Instant.now().plusSeconds(30),cancel::get);
        try(var execution=engine.query(QueryRequest.cypher("MATCH (n:Person) RETURN n","g"),b)){execution.next();cancel.set(true);assertThrows(IllegalStateException.class,execution::hasNext);assertEquals(execution.metrics().count(CURSORS_OPENED),execution.metrics().count(CURSORS_CLOSED));}
        try(var execution=engine.query(QueryRequest.cypher("MATCH (n:Person) RETURN DISTINCT n","g"),new QueryBudget(1,0,Instant.now().plusSeconds(30),()->false))){assertThrows(IllegalStateException.class,execution::hasNext);assertEquals(0,execution.metrics().retainedBytes());}
        assertThrows(UnsupportedOperationException.class,()->engine.query(QueryRequest.cypher("MATCH (a)-[r]->(b)-[s]->(c) RETURN c","g"),budget()));
        assertThrows(IllegalArgumentException.class,()->engine.query(QueryRequest.cypher("MATCH (n) RETURN n","other"),budget()));
    }
    @Test void cachedCypherPlansKeepCursorAndBudgetStatePerExecution() {
        var engine = engine();
        var request = QueryRequest.cypher("MATCH (n:Person) RETURN DISTINCT n.name AS name", "g");
        var prepared = engine.prepareCypher(request, budget());
        assertSame(prepared, engine.prepareCypher(request, budget()));
        try (var first = prepared.execute(budget()); var second = prepared.execute(budget())) {
            var expected = first.next();
            assertEquals(0, second.metrics().count(RESULT_ROWS));
            assertEquals(expected, second.next());
            first.close();
            assertTrue(second.hasNext());
        }
        var tiny = new QueryBudget(1, 0, Instant.now().plusSeconds(30), () -> false);
        assertSame(prepared, engine.prepareCypher(request, tiny));
        try (var execution = prepared.execute(tiny)) {
            assertThrows(IllegalStateException.class, execution::hasNext);
            assertEquals(0, execution.metrics().retainedBytes());
            assertEquals(execution.metrics().count(CURSORS_OPENED), execution.metrics().count(CURSORS_CLOSED));
        }
        try (var execution = prepared.execute(budget())) {
            var rows = new ArrayList<QueryRow>(); execution.forEachRemaining(rows::add);
            assertEquals(1000, rows.size());
            assertEquals(0, execution.metrics().retainedBytes());
        }
    }
}
