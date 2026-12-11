package io.euphorya.federation.resolution;

import io.euphorya.algebra.*;
import io.euphorya.model.*;
import io.euphorya.source.*;
import io.euphorya.source.resolution.*;
import java.util.*;

/** Read identity evidence from a pinned imported RDF snapshot. No implicit ontology guessing. */
public final class ReferenceProfiles {
    private ReferenceProfiles() {}
    public record Mapping(GraphScope graph, Term.Iri typePredicate, Term.Iri type, List<Term.Iri> labels,
                          Map<String,Term.Iri> identifiers, Map<String,Term.Iri> context) {
        public Mapping {labels=List.copyOf(labels);identifiers=Map.copyOf(identifiers);context=Map.copyOf(context);
            if(new HashSet<>(context.values()).size()!=context.size())throw new IllegalArgumentException("Context evidence must use independent predicates");
            for(var predicate:context.values())if(labels.contains(predicate)||identifiers.containsValue(predicate)||predicate.equals(typePredicate))
                throw new IllegalArgumentException("Context evidence cannot repeat names, types or identifiers");
            if(labels.isEmpty()||labels.size()>8||identifiers.size()>16||context.size()>16)throw new IllegalArgumentException("Invalid reference mapping");}
    }
    public record Snapshot(List<EntityProfile> profiles, Runnable validate) {
        public Snapshot {profiles=List.copyOf(profiles);}
    }
    public static Snapshot read(RdfDataset dataset, Mapping mapping, int maxProfiles, QueryBudget budget, QueryMetrics metrics) {
        var dependencies=List.of(new LogicalPlan.Match(mapping.graph(),new Slot.Variable("s"),new Slot.Variable("p"),new Slot.Variable("o")));
        var pinned=dataset.dataVersion(dependencies).orElseThrow(()->new IllegalArgumentException("Reference evidence requires a verified snapshot"));
        Runnable validate=()->{budget.check();if(!Optional.of(pinned).equals(dataset.dataVersion(dependencies)))throw new IllegalStateException("Reference evidence generation changed");};
        var result=new ArrayList<EntityProfile>();var seen=new HashSet<Term.Iri>();long retained=0;
        var typed=new LogicalPlan.Match(mapping.graph(),new Slot.Variable("entity"),new Slot.Constant(mapping.typePredicate()),new Slot.Constant(mapping.type()));
        try(var entities=dataset.source(typed).open(Map.of(),budget,metrics)){
            while(entities.hasNext()){
                validate.run();var value=entities.next().values().get("entity");if(!(value instanceof Term.Iri entity)||!seen.add(entity))continue;
                if(result.size()==maxProfiles)throw new IllegalStateException("Reference profile limit exceeded");
                var names=new TreeSet<String>();for(var label:mapping.labels())names.addAll(objects(dataset,mapping.graph(),entity,label,budget,metrics));
                if(names.isEmpty())throw new IllegalArgumentException("Reference entity has no mapped labels: "+entity.value());
                var ids=fields(dataset,mapping.graph(),entity,mapping.identifiers(),budget,metrics);
                var context=fields(dataset,mapping.graph(),entity,mapping.context(),budget,metrics);
                var profile=new EntityProfile(mapping.type(),names,ids,context,Optional.of(entity));
                retained=Math.addExact(retained,2048L+8L*profile.toString().length());if(retained>budget.memoryBytes())throw new IllegalStateException("Reference evidence memory limit exceeded");
                result.add(profile);
            }
        }
        validate.run();return new Snapshot(result,validate);
    }
    private static Map<String,String> fields(RdfDataset data,GraphScope graph,Term.Iri entity,Map<String,Term.Iri> mapping,QueryBudget budget,QueryMetrics metrics){
        var result=new TreeMap<String,String>();mapping.forEach((key,predicate)->{
            var values=objects(data,graph,entity,predicate,budget,metrics);
            if(values.size()>1)throw new IllegalArgumentException("Reference identity field is not single valued: "+key);
            if(!values.isEmpty())result.put(key,values.iterator().next());
        });return result;
    }
    private static Set<String> objects(RdfDataset data,GraphScope graph,Term.Iri entity,Term.Iri predicate,QueryBudget budget,QueryMetrics metrics){
        var result=new TreeSet<String>();var pattern=new LogicalPlan.Match(graph,new Slot.Constant(entity),new Slot.Constant(predicate),new Slot.Variable("v"));
        try(var rows=data.source(pattern).open(Map.of(),budget,metrics)){
            while(rows.hasNext()){
                budget.check();var v=rows.next().values().get("v");String s;
                if(v instanceof Term.Iri iri)s=iri.value();else if(v instanceof Term.Literal l)s=l.lexical();else throw new IllegalArgumentException("Reference evidence must be scalar");
                if(s.length()>512||result.size()>=8&&!result.contains(s))throw new IllegalStateException("Reference field evidence limit exceeded");
                if(!s.isBlank())result.add(s);
            }
        }return result;
    }
}
