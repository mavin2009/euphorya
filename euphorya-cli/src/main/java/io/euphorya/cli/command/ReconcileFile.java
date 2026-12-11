package io.euphorya.cli.command;

import io.euphorya.algebra.GraphScope;
import io.euphorya.federation.resolution.*;
import io.euphorya.model.*;
import io.euphorya.rdf.io.RdfDocuments;
import io.euphorya.rdf.memory.MemoryRdfDataset;
import io.euphorya.source.*;
import io.euphorya.source.resolution.*;
import io.euphorya.text.lucene.resolution.LuceneEntityCandidates;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;

/** Explicit bounded reconciliation job. Emits a complete staging graph only after validation;
 * never modifies the source file or a running database.
 */
public final class ReconcileFile {
    private ReconcileFile() {}
    public static void run(String file,String configuration) throws Exception {
        var configPath=Path.of(configuration).toAbsolutePath();
        if(Files.size(configPath)>65536)throw new IllegalArgumentException("Reconciliation configuration exceeds 64 KiB");
        var p=new Properties();try(var in=Files.newBufferedReader(configPath)){p.load(in);}
        var c=new Configuration(p);var namespace=new Term.Iri(c.required("entity.namespace"));var type=new Term.Iri(c.required("entity.type"));
        String key=c.required("source.key");var fields=new ArrayList<TableMentions.Field>();
        for(var id:c.required("source.fields").split(",")){
            id=id.strip();if(id.isEmpty())throw new IllegalArgumentException("Empty source field");String prefix="field."+id+".";
            fields.add(new TableMentions.Field(c.required(prefix+"column"),c.get(prefix+"role",id),type,c.mapping(prefix+"identifier."),c.mapping(prefix+"context.")));
        }
        var policy=new ReconciliationPolicy(namespace,Double.parseDouble(c.get("name-threshold","0.72")),Integer.parseInt(c.get("minimum-context","2")),
                Integer.parseInt(c.get("max-mentions","100000")),Integer.parseInt(c.get("max-profiles","20000")),Integer.parseInt(c.get("max-candidates","128")));
        long memory=Long.parseLong(c.get("memory-bytes","67108864")),disk=Long.parseLong(c.get("index-disk-bytes","268435456"));
        int response=Integer.parseInt(c.get("output-bytes","16777216"));long seconds=Long.parseLong(c.get("timeout-seconds","60"));
        if(seconds<1||seconds>3600||memory<1||memory>(1L<<30)||disk<1||disk>(16L<<30)||response<1||response>256L<<20)throw new IllegalArgumentException("Invalid reconciliation job limits");
        String referenceFile=c.get("reference.path","");String format=c.get("reference.format","turtle");
        var labels=Arrays.stream(c.get("reference.labels","http://www.w3.org/2000/01/rdf-schema#label,http://www.w3.org/2004/02/skos/core#altLabel").split(",")).map(String::strip).map(Term.Iri::new).toList();
        var identifiers=iris(c.mapping("reference.identifier."));var context=iris(c.mapping("reference.context."));c.validate();
        var budget=new QueryBudget(memory,0,Instant.now().plusSeconds(seconds),()->false);var metrics=new QueryMetrics();
        List<EntityProfile> reference=List.of();
        if(!referenceFile.isBlank()){
            var path=configPath.getParent().resolve(referenceFile).normalize();long max=Math.min(memory/4,8L<<20);
            byte[] bytes;try(var in=Files.newInputStream(path)){bytes=in.readNBytes((int)max+1);}if(bytes.length>max)throw new IllegalStateException("Reference document exceeds bounded file import; use the Java snapshot API for larger graphs");
            var quads=RdfDocuments.parse(bytes,format,namespace.value(),max,policy.maxProfiles()*64,budget::check);
            var data=new MemoryRdfDataset("default",quads);
            reference=ReferenceProfiles.read(data,new ReferenceProfiles.Mapping(new GraphScope.Default(),new Term.Iri("http://www.w3.org/1999/02/22-rdf-syntax-ns#type"),type,labels,identifiers,context),policy.maxProfiles(),budget,metrics).profiles();
        }
        var path=Path.of(file).toAbsolutePath().normalize();var source=TableFiles.discover(path,Math.min(memory/4,16L<<20),budget).table();
        final ReconciliationResult result;
        try(var snapshot=source.open(budget);var mentions=TableMentions.open(snapshot,new Term.Iri(path.toUri().toString()),key,fields,budget,metrics)){
            var reconciler=new EntityReconciler(policy,(profiles,b)->new LuceneEntityCandidates(profiles,disk,b));
            result=reconciler.reconcile(()->mentions,reference,budget);
        }
        byte[] output=RdfDocuments.write(result.quads().iterator(),"ntriples",response,budget::check);
        budget.check();System.out.write(output);System.out.flush();System.err.println("reconciliation="+result.stats());
    }
    private static Map<String,Term.Iri> iris(Map<String,String> values){var result=new TreeMap<String,Term.Iri>();values.forEach((k,v)->result.put(k,new Term.Iri(v)));return result;}
    private static final class Configuration {
        final Properties p;final Set<String> used=new HashSet<>();Configuration(Properties p){this.p=p;}
        String get(String key,String fallback){used.add(key);return p.getProperty(key,fallback).strip();}
        String required(String key){var value=get(key,"");if(value.isBlank())throw new IllegalArgumentException("Missing reconciliation property: "+key);return value;}
        Map<String,String> mapping(String prefix){var result=new TreeMap<String,String>();for(var key:p.stringPropertyNames())if(key.startsWith(prefix)){String name=key.substring(prefix.length());if(name.isEmpty())throw new IllegalArgumentException("Empty evidence key");result.put(name,required(key));}return result;}
        void validate(){for(var key:p.stringPropertyNames())if(!used.contains(key))throw new IllegalArgumentException("Unknown reconciliation property: "+key);}
    }
}
