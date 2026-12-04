package io.euphorya.cli;

import io.euphorya.algebra.QueryRequest;
import io.euphorya.engine.EuphoryaEngine;
import io.euphorya.federation.AutoCatalog;
import io.euphorya.federation.enrichment.*;
import io.euphorya.rdf.memory.MemoryRdfDataset;
import io.euphorya.rdf.io.RdfDocuments;
import io.euphorya.text.lucene.LuceneRdfIndex;
import io.euphorya.planner.*;
import io.euphorya.model.*;
import io.euphorya.source.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;

/** Test-only process adapter: externally supplied CSV, keys and query cases; no domain-specific schema. */
public final class ExternalTableExercise {
    private static QueryBudget budget(){return new QueryBudget(64L<<20,0,Instant.now().plusSeconds(60),()->false);}
    public static void main(String[] args) throws Exception {
        var path=Path.of(args[0]).toAbsolutePath();var keys=List.of(args[1].split(",",-1));
        long start=System.nanoTime();var discovered=TableFiles.discover(path,16L<<20,budget());var table=discovered.table();
        System.out.println("{\"event\":\"discovery\",\"rows\":"+table.discoveryRows()+",\"bytes\":"+table.discoveryBytes()
                +",\"milliseconds\":"+(System.nanoTime()-start)/1e6+",\"schema\":"+json(table.schema())+"}");
        LuceneRdfIndex reference=null;
        try {
        if(args.length==5){
            var properties=new Properties();try(var reader=Files.newBufferedReader(Path.of(args[4]))){properties.load(reader);}
            var plan=EnrichmentPlan.from(properties);
            var quads=RdfDocuments.parse(Files.readAllBytes(Path.of(args[3])),"turtle","urn:reference:",64L<<20,100000,budget()::check);
            reference=new LuceneRdfIndex(new MemoryRdfDataset("default",quads),quads,Set.copyOf(plan.labels()),LuceneRdfIndex.Limits.defaults(),budget());
            table=new EnrichedTable(table,reference,plan);
        }else if(args.length!=3)throw new IllegalArgumentException("Expected CSV, keys, queries and optional reference Turtle/enrichment properties");
        var registration=AutoCatalog.builder("urn:exercise:","default").add(
                new SourceSpec("input",discovered.kind(),path.toUri(),Map.of()),"rows",table,keys,table.foreignKeys()).build();
        try(var session=registration.open(budget())){
            var engine=new EuphoryaEngine(session.rdf("default",reference),session.graph("default"));int index=0;
            for(String line:Files.readAllLines(Path.of(args[2]))){
                var parts=line.split("\t",-1);String query=new String(Base64.getDecoder().decode(parts[1]),StandardCharsets.UTF_8);
                var request=parts[0].equals("sparql")?QueryRequest.sparql(query,"urn:exercise:"):QueryRequest.cypher(query,"default");
                start=System.nanoTime();long rows=0;QueryMetrics metrics;
                var queryBudget=budget();String physical="";long candidates=0;boolean fallback=false;double planningMs=0;
                io.euphorya.runtime.QueryExecution execution;
                if(parts[0].equals("sparql")){
                    var options=parts.length>2&&parts[2].equals("baseline")
                            ?new PlannerOptions(64L<<20,10,100000,false,false,false,false,false,false):PlannerOptions.defaults(64L<<20);
                    var prepared=engine.prepare(request,options,queryBudget);
                    physical=Explain.text(prepared.plan().root());candidates=prepared.planning().candidates();fallback=prepared.planning().usedFallback();
                    planningMs=(System.nanoTime()-start)/1e6;execution=prepared.execute(queryBudget);
                }else execution=engine.query(request,queryBudget);
                try(var result=execution){
                    metrics=result.metrics();
                    while(result.hasNext()){
                        var values=new TreeMap<String,String>();result.next().values().forEach((k,v)->values.put(k,lexical(v)));
                        System.out.println("{\"event\":\"row\",\"case\":"+index+",\"values\":"+json(values)+"}");rows++;
                    }
                }
                if(metrics.retainedBytes()!=0||metrics.count(QueryMetrics.Counter.CURSORS_OPENED)!=metrics.count(QueryMetrics.Counter.CURSORS_CLOSED))
                    throw new AssertionError("Query did not release its memory/cursors");
                System.out.println("{\"event\":\"query\",\"case\":"+index+",\"rows\":"+rows+",\"milliseconds\":"+(System.nanoTime()-start)/1e6
                        +",\"planning_ms\":"+planningMs+",\"candidates\":"+candidates+",\"fallback\":"+fallback+",\"plan\":"+quote(physical)+",\"peak_bytes\":"+metrics.peakBytes()+",\"counters\":"+json(metrics.counters())+",\"indexes\":"+quote(session.indexes().toString())+"}");index++;
            }
        }
        }finally{if(reference!=null)reference.close();}
    }
    private static String lexical(QueryValue value){
        return switch(value){
            case Term.Iri i -> i.value();case Term.Literal l -> l.lexical();
            case GraphValue.Text t -> t.value();case GraphValue.Integer i -> Long.toString(i.value());
            case GraphValue.Decimal d -> d.lexical();case GraphValue.Floating f -> Double.toString(f.value());case GraphValue.Bool b -> Boolean.toString(b.value());
            case GraphValue.Null ignored -> null;
            default -> throw new IllegalArgumentException("Exercise expects scalar projections");
        };
    }
    private static String json(Map<?,?> values){
        var result=new StringJoiner(",","{","}");values.forEach((k,v)->result.add(quote(k.toString())+":"+(v==null?"null":quote(v.toString()))));return result.toString();
    }
    private static String quote(String value){
        var result=new StringBuilder("\"");
        for(int i=0;i<value.length();i++){
            char c=value.charAt(i);
            switch(c){case '"'->result.append("\\\"");case '\\'->result.append("\\\\");default->{if(c<32)result.append(String.format("\\u%04x",(int)c));else result.append(c);}}
        }
        return result.append('"').toString();
    }
}
