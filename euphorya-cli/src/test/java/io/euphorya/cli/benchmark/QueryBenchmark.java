package io.euphorya.cli.benchmark;
import io.euphorya.cli.*;

import io.euphorya.algebra.QueryRequest;
import io.euphorya.engine.*;
import io.euphorya.model.*;
import io.euphorya.planner.*;
import io.euphorya.rdf.memory.MemoryRdfDataset;
import io.euphorya.source.*;
import java.time.Instant;
import java.util.*;

/** Reproducible smoke workload, not JMH or a production throughput claim. */
public final class QueryBenchmark {
    private static Term.Iri iri(String value) { return new Term.Iri("urn:"+value); }
    private static QueryBudget budget() { return new QueryBudget(64L<<20,0,Instant.now().plusSeconds(60),()->false); }
    public static void run(int people) {
        if(people<10||people>100_000) throw new IllegalArgumentException("Use 10..100000 people");
        var data=new ArrayList<Quad>();
        for(int i=0;i<people;i++) {
            data.add(Quad.triple(iri("person:"+i),iri("name"),iri("name:"+i)));
            if(i<10) data.add(Quad.triple(iri("person:"+i),iri("status"),iri("active")));
        }
        var dataset=new MemoryRdfDataset("default",data); var engine=new EuphoryaEngine(dataset);
        var request=QueryRequest.sparql("SELECT ?person ?name WHERE { ?person <urn:name> ?name . ?person <urn:status> <urn:active> }","urn:base:");
        long start=System.nanoTime(); var prepared=engine.prepare(request,budget()); long prepareNanos=System.nanoTime()-start;
        var relations=new ArrayList<PhysicalPlan.Scan>(); scans(prepared.plan().root(),relations);
        relations.sort(Comparator.comparing(s->s.relation().id()));
        var a=relations.get(0); var b=relations.get(1);
        var baselineRoot=new PhysicalPlan.Join(a,b,PhysicalPlan.Algorithm.NESTED_LOOP,10,0,Map.of());
        var baseline=new PreparedSelect(new ExecutionPlan(prepared.plan().language(),prepared.plan().graph(),baselineRoot),
                prepared.planning(),prepared.sources(),prepared.stages(),prepared.snapshotVersion());
        var hashRoot=new PhysicalPlan.Join(a,b,PhysicalPlan.Algorithm.HASH,10,0,Map.of());
        var hash=new PreparedSelect(new ExecutionPlan(prepared.plan().language(),prepared.plan().graph(),hashRoot),
                prepared.planning(),prepared.sources(),prepared.stages(),prepared.snapshotVersion());
        // Warm each path once; timings still include JVM/OS noise and are reported without assertions.
        measure("warmup",baseline,false);measure("warmup",hash,false);measure("warmup",prepared,false);
        var expected=measure("fixed_nested",baseline,true);
        if(!expected.equals(measure("hash",hash,true))||!expected.equals(measure("optimized",prepared,true)))
            throw new AssertionError("Result bag mismatch");
        for(int i=0;i<100;i++) engine.prepare(request,budget());
        System.out.println("dataset_quads="+dataset.size()+" prepare_ns="+prepareNanos+" cache="+engine.cacheStats());
        System.out.print(Explain.text(prepared.plan().root()));
        System.out.println("Result bags equal. Native in-memory fixture only; no external readers, durable RDF, or Cypher execution.");
    }
    public static void runReuse() {
        var data=new ArrayList<Quad>();
        for(int i=0;i<10_000;i++) data.add(Quad.triple(iri("customer:"+i),iri("name"),iri("name:"+i)));
        for(int i=0;i<5_000;i++) data.add(Quad.triple(iri("event:"+i),iri("customer"),iri("customer:"+(i%10))));
        var engine=new EuphoryaEngine(new MemoryRdfDataset("default",data));
        var request=QueryRequest.sparql("SELECT ?event ?name WHERE { ?event <urn:customer> ?customer . ?customer <urn:name> ?name }","urn:base:");
        var indexed=engine.prepare(request,new PlannerOptions(64L<<20,10,100_000,true,false),budget());
        var memo=engine.prepare(request,budget());
        measure("warmup",indexed,false); measure("warmup",memo,false);
        if(!measure("indexed",indexed,true).equals(measure("memoized",memo,true))) throw new AssertionError("Result bag mismatch");
        System.out.print(Explain.text(memo.plan().root()));

        var hubData=new ArrayList<Quad>();
        for(int i=0;i<10_000;i++) hubData.add(Quad.triple(iri("hub"),iri("noise:"+i),iri("value:"+i)));
        for(int i=0;i<1_000;i++) hubData.add(Quad.triple(iri("other:"+i),iri("name"),iri("name:"+i)));
        hubData.add(Quad.triple(iri("hub"),iri("name"),iri("hub-name")));
        var hubQuery=QueryRequest.sparql("SELECT ?name WHERE { <urn:hub> <urn:name> ?name }","urn:base:");
        Map<QueryRow,Long> expected=null;
        for(var mode:MemoryRdfDataset.IndexMode.values()) {
            var prepared=new EuphoryaEngine(new MemoryRdfDataset("default",hubData,mode)).prepare(hubQuery,budget());
            measure("warmup",prepared,false);
            var actual=measure("hub_"+mode,prepared,true);
            if(expected!=null&&!expected.equals(actual)) throw new AssertionError("Compound index result mismatch");
            expected=actual;
        }
        System.out.println("Result bags equal. One warmup and one measured execution per path; native in-memory fixtures only.");
    }
    public static void runDistinct() {
        var data=new ArrayList<Quad>();
        for(int i=0;i<1000;i++) {
            data.add(Quad.triple(iri("person:"+i),iri("name"),iri("name:"+i)));
            for(int j=0;j<100;j++) data.add(Quad.triple(iri("person:"+i),iri("tag"),iri("tag:"+j)));
        }
        var engine=new EuphoryaEngine(new MemoryRdfDataset("default",data));
        var request=QueryRequest.sparql("SELECT DISTINCT ?person ?name WHERE { ?person <urn:name> ?name . ?person <urn:tag> ?tag }","urn:base:");
        var baseline=engine.prepare(request,new PlannerOptions(64L<<20,10,100_000,true,true,false),budget());
        var optimized=engine.prepare(request,budget());
        measure("warmup",baseline,false); measure("warmup",optimized,false);
        if(!measure("distinct_full_join",baseline,true).equals(measure("distinct_existence",optimized,true)))
            throw new AssertionError("Result bag mismatch");
        System.out.print(Explain.text(optimized.plan().root()));
        System.out.println("Result bags equal. One warmup and one measured execution per path; native in-memory fixture only.");
    }
    public static void runProjection() {
        var data=new ArrayList<Quad>();
        for(int i=0;i<1000;i++) for(String predicate:List.of("p","q"))
            data.add(Quad.triple(iri("s"+i),iri(predicate),new Term.Literal("x".repeat(8192)+predicate+i,iri("text"),Optional.empty())));
        var engine=new EuphoryaEngine(new MemoryRdfDataset("default",data));
        var request=QueryRequest.sparql("SELECT ?s WHERE { ?s <urn:p> ?unused . ?s <urn:q> ?other }","urn:base:");
        // Disable indexed joins in BOTH plans to isolate projected hash-state width.
        var baseline=engine.prepare(request,new PlannerOptions(64L<<20,10,100_000,false,false,false,false),budget());
        var pruned=engine.prepare(request,new PlannerOptions(64L<<20,10,100_000,false,false,false,true),budget());
        measure("warmup",baseline,false); measure("warmup",pruned,false);
        if(!measure("wide_hash",baseline,true).equals(measure("projected_hash",pruned,true))) throw new AssertionError("Result bag mismatch");
        System.out.print(Explain.text(pruned.plan().root()));
        System.out.println("Result bags equal. Retained bytes are query accounting, not dataset size or JVM heap. One warmup and one measurement per plan.");
    }
    private static Map<QueryRow,Long> measure(String name,PreparedSelect plan,boolean report) {
        var bag=new HashMap<QueryRow,Long>();long start=System.nanoTime();
        try(var execution=plan.execute(budget())) {
            execution.forEachRemaining(row->bag.merge(row,1L,Long::sum));
            if(execution.metrics().retainedBytes()!=0 || execution.metrics().count(QueryMetrics.Counter.CURSORS_OPENED)!=execution.metrics().count(QueryMetrics.Counter.CURSORS_CLOSED))
                throw new AssertionError("Execution leaked accounted state or cursors");
            if(report) {
                var m=execution.metrics();
                System.out.println(name+" elapsed_ns="+(System.nanoTime()-start)+" results="+m.count(QueryMetrics.Counter.RESULT_ROWS)
                        +" scan_values="+m.count(QueryMetrics.Counter.SCAN_VALUES)+" examined="+m.count(QueryMetrics.Counter.EXAMINED)+" scans="+m.count(QueryMetrics.Counter.SCANS)
                        +" lookups="+m.count(QueryMetrics.Counter.LOOKUPS)+" join_candidates="+m.count(QueryMetrics.Counter.JOIN_CANDIDATES)
                        +" memo_hits="+m.count(QueryMetrics.Counter.MEMO_HITS)+" memo_misses="+m.count(QueryMetrics.Counter.MEMO_MISSES)
                        +" memo_evictions="+m.count(QueryMetrics.Counter.MEMO_EVICTIONS)+" memo_bypasses="+m.count(QueryMetrics.Counter.MEMO_BYPASSES)
                        +" semi_matches="+m.count(QueryMetrics.Counter.SEMI_MATCHES)+" retained_peak_bytes="+m.peakBytes());
            }
        }
        return bag;
    }
    private static void scans(PhysicalPlan plan,List<PhysicalPlan.Scan> output) {
        switch(plan) {
            case PhysicalPlan.Scan s->output.add(s);
            case PhysicalPlan.CompatibilityJoin j->{scans(j.left(),output);scans(j.right(),output);}
            case PhysicalPlan.Join j->{scans(j.left(),output);scans(j.right(),output);}
            case PhysicalPlan.Modify ignored -> throw new AssertionError("Unexpected modifier in BGP fixture");
            case PhysicalPlan.Filter ignored -> throw new AssertionError("Unexpected FILTER in BGP fixture");
            case PhysicalPlan.Extend ignored -> throw new AssertionError("Unexpected BIND in BGP fixture");
            case PhysicalPlan.Minus ignored -> throw new AssertionError("Unexpected MINUS in BGP fixture");
            case PhysicalPlan.Values ignored->{ }
            case PhysicalPlan.Union u->{scans(u.left(),output);scans(u.right(),output);}
            case PhysicalPlan.Unit ignored->{ }
        }
    }
}
