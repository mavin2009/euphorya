package io.euphorya.cli.demo;
import io.euphorya.cli.*;

import io.euphorya.algebra.*;
import io.euphorya.connectors.CsvConnector;
import io.euphorya.engine.*;
import io.euphorya.federation.FederatedSession;
import io.euphorya.graph.memory.MemoryPropertyGraph;
import io.euphorya.model.*;
import io.euphorya.planner.GraphPlan;
import io.euphorya.rdf.memory.MemoryRdfDataset;
import io.euphorya.source.*;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import static io.euphorya.source.QueryMetrics.Counter.*;

public final class GraphAndLakeDemo {
    private static QueryBudget budget(){return new QueryBudget(64L<<20,0,Instant.now().plusSeconds(60),()->false);}
    private static Term.Iri iri(String name){return new Term.Iri("urn:"+name);}
    private static GraphValue.EntityId id(String name){return new GraphValue.EntityId("g",name);}
    public static void benchmarkGraph(){
        var nodes=new ArrayList<PropertyGraphSource.Node>();
        for(int i=0;i<10000;i++)nodes.add(new PropertyGraphSource.Node(id("n"+i),i==0?Set.of("Person","Selected"):Set.of("Person"),Map.of("name",new GraphValue.Text("N"+i))));
        var edges=List.of(new PropertyGraphSource.Edge(id("e1"),id("n1"),id("n0"),"KNOWS",Map.of()),
                new PropertyGraphSource.Edge(id("e2"),id("n1"),id("n0"),"KNOWS",Map.of()),
                new PropertyGraphSource.Edge(id("self"),id("n0"),id("n0"),"KNOWS",Map.of()));
        var graph=new MemoryPropertyGraph("g",nodes,edges);var engine=new EuphoryaEngine(null,graph);
        var prepared=engine.prepareCypher(QueryRequest.cypher("MATCH (a:Person)-[r:KNOWS]->(b:Selected) RETURN a.name AS name, r","g"),budget());
        var p=prepared.plan();var fixed=new PreparedCypher(new GraphPlan(p.graph(),p.pattern(),"a",p.labels(),p.projections(),p.distinct(),p.offset(),p.limit(),10000),graph);
        measure("warmup",fixed,false);measure("warmup",prepared,false);
        if(!measure("fixed_seed",fixed,true).equals(measure("selective_seed",prepared,true)))throw new AssertionError("Cypher result bag mismatch");
        System.out.println(prepared.plan().explain());System.out.println("Result bags equal; native one-hop fixture, one warmup and one measurement per plan.");
    }
    private static Map<QueryRow,Long> measure(String label,PreparedCypher plan,boolean report){
        var bag=new HashMap<QueryRow,Long>();long start=System.nanoTime();
        try(var execution=plan.execute(budget())){execution.forEachRemaining(r->bag.merge(r,1L,Long::sum));var m=execution.metrics();
            if(m.retainedBytes()!=0||m.count(CURSORS_OPENED)!=m.count(CURSORS_CLOSED))throw new AssertionError("Cursor/state leak");
            if(report)System.out.println(label+" elapsed_ns="+(System.nanoTime()-start)+" results="+m.count(RESULT_ROWS)+" examined="+m.count(EXAMINED)+" node_scans="+m.count(NODE_SCANS)+" edge_lookups="+m.count(EDGE_LOOKUPS)+" retained_peak_bytes="+m.peakBytes());}
        return bag;
    }
    public static void lake() throws Exception {
        var directory=Files.createTempDirectory("euphorya-lake-demo-");var file=directory.resolve("people.csv");
        try {
            Files.writeString(file,"id,name\r\n1,Ada\r\n2,Bob\r\n");
            var schema=Map.of("id",TableSource.Type.INTEGER,"name",TableSource.Type.TEXT);
            var source=new SourceSpec("people",SourceSpec.Kind.CSV,file.toUri(),Map.of());
            var rdf=new GraphMapping("names","people","people",new GraphScope.Default(),new GraphMapping.TermMap.IriTemplate("urn:person:{id}"),
                    List.of(new GraphMapping.Property(iri("name"),new GraphMapping.TermMap.LiteralColumn("name",new Term.Iri("http://www.w3.org/2001/XMLSchema#string"),Optional.empty()))),List.of("id"));
            var nodes=new PropertyGraphMapping.Nodes("persons","people","people","g",List.of("id"),Set.of("Person"),Map.of("name","name"));
            var catalog=new Catalog(1,Map.of("people",source),List.of(rdf,nodes));
            var tables=Map.of(new FederatedSession.Table("people","people"),new CsvConnector().table(file,schema));
            var nativeRdf=new MemoryRdfDataset("default",List.of(Quad.triple(iri("person:1"),iri("status"),iri("active"))));
            try(var session=FederatedSession.open(catalog,tables,budget())) {
                var engine=new EuphoryaEngine(session.rdf("default",nativeRdf),session.graph("g"));
                for(var request:List.of(QueryRequest.sparql("SELECT ?name WHERE {?s <urn:name> ?name . ?s <urn:status> <urn:active>}","urn:base:"),QueryRequest.cypher("MATCH (p:Person) RETURN p.name AS name","g"))) {
                    try(var execution=engine.query(request,budget())) {
                        execution.forEachRemaining(row->System.out.println(request.language()+" "+row));
                        System.out.println("table_scans="+execution.metrics().count(TABLE_SCANS)+" table_rows="+execution.metrics().count(TABLE_ROWS)+" retained_after_close="+execution.metrics().retainedBytes());
                    }
                }
                System.out.println("source_consistency="+session.consistency());
            }
            if(nativeRdf.size()!=1)throw new AssertionError("Native graph changed");
            System.out.println("Native RDF plus live CSV join and Cypher over the same file; no imported triples or nodes.");
        } finally {Files.deleteIfExists(file);Files.deleteIfExists(directory);}
    }
}
