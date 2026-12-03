package io.euphorya.conformance.cypher;
import io.euphorya.conformance.support.Evidence;
import io.euphorya.conformance.support.RdfOracle;

import io.euphorya.algebra.QueryRequest;
import io.euphorya.engine.EuphoryaEngine;
import io.euphorya.graph.memory.MemoryPropertyGraph;
import io.euphorya.model.*;
import io.euphorya.source.*;
import org.junit.jupiter.api.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;
import static org.junit.jupiter.api.Assertions.*;
import static io.euphorya.source.QueryMetrics.Counter.*;

/** Explicitly selected unmodified M23 scenarios. Setup CREATE statements are fixture setup, not engine support. */
class OpenCypherSelectedIT {
    record Fixture(String file,int number,String setup,MemoryPropertyGraph graph) {}
    @BeforeAll static void reset() throws Exception{Evidence.reset("opencypher-selected");}
    @TestFactory List<DynamicTest> scenarios() {
        var fixtures=List.of(
            new Fixture("Match1.feature",1,"",graph(List.of(),List.of())),
            new Fixture("Match1.feature",2,"CREATE (:A), (:B {name: 'b'}), ({name: 'c'})",
                    graph(List.of(node("a",Set.of("A"),Map.of()),node("b",Set.of("B"),Map.of("name",new GraphValue.Text("b"))),node("c",Set.of(),Map.of("name",new GraphValue.Text("c")))),List.of())),
            new Fixture("Match1.feature",3,"CREATE (:A:B:C), (:A:B), (:A:C), (:B:C), (:A), (:B), (:C), ({name: ':A:B:C'}), ({abc: 'abc'}), ()",
                    graph(List.of(node("abc",Set.of("A","B","C"),Map.of()),node("ab",Set.of("A","B"),Map.of()),node("ac",Set.of("A","C"),Map.of()),node("bc",Set.of("B","C"),Map.of()),node("a",Set.of("A"),Map.of()),node("b",Set.of("B"),Map.of()),node("c",Set.of("C"),Map.of()),node("name",Set.of(),Map.of("name",new GraphValue.Text(":A:B:C"))),node("prop",Set.of(),Map.of("abc",new GraphValue.Text("abc"))),node("empty",Set.of(),Map.of())),List.of())),
            new Fixture("Match2.feature",1,"",graph(List.of(),List.of())),
            new Fixture("Match2.feature",2,"CREATE (:A)-[:T1]->(:B), (:B)-[:T2]->(:A), (:B)-[:T3]->(:B), (:A)-[:T4]->(:A)",labelEdges()));
        return fixtures.stream().map(f->DynamicTest.dynamicTest(f.file()+"#"+f.number(),()->Evidence.check("opencypher-selected",f.file()+"#"+f.number(),()->run(f)))).toList();
    }
    private void run(Fixture fixture) throws Exception {
        String text;
        try(var input=getClass().getResourceAsStream("/upstream/opencypher/"+fixture.file())){assertNotNull(input);text=new String(input.readAllBytes(),StandardCharsets.UTF_8);}
        var scenario=Pattern.compile("(?ms)^  Scenario: \\["+fixture.number()+"] (.*?)(?=^  Scenario(?: Outline)?: |\\z)").matcher(text);
        assertTrue(scenario.find(),"Pinned scenario missing");String body=scenario.group(1);
        var setup=Pattern.compile("(?s)And having executed:\\s*\"\"\"(.*?)\"\"\"").matcher(body);
        assertEquals(fixture.setup(),setup.find()?setup.group(1).strip().replaceAll("\\s+"," "):"","Setup must agree with upstream");
        var query=Pattern.compile("(?s)When executing query:\\s*\"\"\"(.*?)\"\"\"").matcher(body);assertTrue(query.find());
        var table=Pattern.compile("(?s)Then the result should be, in any order:(.*?)And no side effects").matcher(body);assertTrue(table.find());
        var lines=table.group(1).lines().map(String::strip).filter(s->s.startsWith("|")).toList();
        String column=cell(lines.getFirst());var expected=new HashMap<String,Long>();
        lines.stream().skip(1).map(OpenCypherSelectedIT::cell).forEach(v->expected.merge(v,1L,Long::sum));
        var graph=fixture.graph();var before=snapshot(graph);var engine=new EuphoryaEngine(null,graph);
        var actual=new HashMap<String,Long>();
        try(var execution=engine.query(QueryRequest.cypher(query.group(1).strip(),"g"),RdfOracle.budget())) {
            while(execution.hasNext()) {
                var row=execution.next();assertEquals(Set.of(column),row.values().keySet());
                String value=switch((GraphValue)row.values().get(column)) {
                    case GraphValue.Node n -> render(graph.node(n.id(),RdfOracle.budget(),new QueryMetrics()).orElseThrow());
                    case GraphValue.Relationship r -> "[:"+before.edges().get(r.id()).type()+"]";
                    default -> throw new AssertionError("Unsupported selected TCK value");
                };
                actual.merge(value,1L,Long::sum);
            }
            assertEquals(0,execution.metrics().retainedBytes());assertEquals(execution.metrics().count(CURSORS_OPENED),execution.metrics().count(CURSORS_CLOSED));
        }
        assertEquals(expected,actual);assertEquals(before,snapshot(graph),"No side effects");
    }
    static String cell(String row){return row.substring(1,row.length()-1).strip();}
    static String render(PropertyGraphSource.Node node){
        String labels=String.join("",node.labels().stream().sorted().map(l->":"+l).toList());
        String properties=node.properties().isEmpty()?"":(labels.isEmpty()?"":" ")+"{"+String.join(", ",node.properties().entrySet().stream().sorted(Map.Entry.comparingByKey()).map(e->e.getKey()+": '"+((GraphValue.Text)e.getValue()).value()+"'").toList())+"}";
        return "("+labels+properties+")";
    }
    record Snapshot(Map<GraphValue.EntityId,PropertyGraphSource.Node> nodes,Map<GraphValue.EntityId,PropertyGraphSource.Edge> edges){}
    static Snapshot snapshot(PropertyGraphSource graph){
        var nodes=new HashMap<GraphValue.EntityId,PropertyGraphSource.Node>();var edges=new HashMap<GraphValue.EntityId,PropertyGraphSource.Edge>();
        try(var cursor=graph.nodes(Set.of(),RdfOracle.budget(),new QueryMetrics())) {while(cursor.hasNext()){var node=cursor.next();nodes.put(node.id(),node);
            try(var adjacent=graph.edges(node.id(),io.euphorya.algebra.PropertyPattern.Direction.OUTGOING,Set.of(),RdfOracle.budget(),new QueryMetrics())){while(adjacent.hasNext()){var edge=adjacent.next();edges.put(edge.id(),edge);}}}}
        return new Snapshot(nodes,edges);
    }
    static GraphValue.EntityId id(String value){return new GraphValue.EntityId("g",value);}
    static PropertyGraphSource.Node node(String id,Set<String> labels,Map<String,GraphValue> properties){return new PropertyGraphSource.Node(id(id),labels,properties);}
    static MemoryPropertyGraph graph(List<PropertyGraphSource.Node> nodes,List<PropertyGraphSource.Edge> edges){return new MemoryPropertyGraph("g",nodes,edges);}
    static MemoryPropertyGraph labelEdges(){var nodes=new ArrayList<PropertyGraphSource.Node>();var edges=new ArrayList<PropertyGraphSource.Edge>();
        String[][] labels={{"A","B"},{"B","A"},{"B","B"},{"A","A"}};
        for(int i=0;i<labels.length;i++){String left="l"+i,right="r"+i;nodes.add(node(left,Set.of(labels[i][0]),Map.of()));nodes.add(node(right,Set.of(labels[i][1]),Map.of()));edges.add(new PropertyGraphSource.Edge(id("e"+i),id(left),id(right),"T"+(i+1),Map.of()));}
        return graph(nodes,edges);
    }
}
