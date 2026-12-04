package io.euphorya.federation.internal.enrichment;

import io.euphorya.federation.enrichment.EnrichmentPlan;
import io.euphorya.algebra.*;
import io.euphorya.model.*;
import io.euphorya.source.*;
import io.euphorya.source.support.RowMemory;
import java.util.*;
import java.util.function.Supplier;
import static io.euphorya.source.QueryMetrics.Counter.*;

/** Snapshot-local exact entity resolution. No full-reference label index or source row cache. */
public final class ReferenceResolver implements AutoCloseable {
    public record Resolution(Term.Iri entity,String label,String status){}
    private record Key(String operation,String value){}
    private record Entry(Resolution result,long bytes){}
    private record Step(Term.Iri entity,int depth){}
    private final RdfDataset reference;
    private final EnrichmentPlan plan;
    private final String version;
    private final List<LogicalPlan.Match> dependencies;
    private final Optional<DataVersion> pinned;
    private final LinkedHashMap<Key,Entry> cache=new LinkedHashMap<>(16,.75f,true);
    private long cacheBytes;private boolean closed;
    public ReferenceResolver(RdfDataset reference,EnrichmentPlan plan){
        this.reference=Objects.requireNonNull(reference);this.plan=plan;version=reference.version();
        var predicates=new LinkedHashSet<>(plan.labels());predicates.add(plan.typePredicate());predicates.add(plan.subclassPredicate());
        predicates.addAll(plan.constraints().keySet());plan.projections().forEach(p->predicates.add(p.relation()));
        plan.contexts().forEach(c->c.predicate().ifPresent(predicates::add));
        dependencies=predicates.stream().map(p->pattern(new Slot.Variable("s"),p,new Slot.Variable("o"))).toList();
        pinned=reference.dataVersion(dependencies);
    }
    private GraphScope graph(){return plan.referenceGraph().<GraphScope>map(g->new GraphScope.Named(new Slot.Constant(g))).orElseGet(GraphScope.Default::new);}
    private LogicalPlan.Match pattern(Slot subject,Term.Iri predicate,Slot object){return new LogicalPlan.Match(graph(),subject,new Slot.Constant(predicate),object);}
    public PlanningVersion planningVersion(){if(closed)throw new IllegalStateException("Enrichment snapshot closed");return reference.planningVersion(dependencies);}
    public Optional<DataVersion> dataVersion(){guard();return pinned;}
    public long cacheBytes(){return cacheBytes;}
    private void guard(){
        if(closed)throw new IllegalStateException("Enrichment snapshot closed");
        if(!version.equals(reference.version())||pinned.isPresent()&&!pinned.equals(reference.dataVersion(dependencies)))
            throw new IllegalStateException("Reference graph generation changed; reopen the enrichment session");
    }
    public Resolution resolve(GraphValue value,QueryBudget budget,QueryMetrics metrics){
        return resolve(value,Map.of(),budget,metrics);
    }
    public Resolution resolve(GraphValue value,Map<String,GraphValue> context,QueryBudget budget,QueryMetrics metrics){
        guard();budget.check();
        if(value==GraphValue.Null.INSTANCE)return new Resolution(null,null,"NULL");
        if(!(value instanceof GraphValue.Text text))throw new IllegalArgumentException("Entity labels require text values");
        Term.Iri parsed=null;try{parsed=new Term.Iri(text.value());}catch(IllegalArgumentException ignored){}
        final Term.Iri identifier=parsed;
        String normalized=identifier!=null?text.value():plan.folded()?TextMatch.fold(text.value()):text.value();
        var cacheKey=new StringBuilder(identifier==null?"label:":"iri:").append(normalized.length()).append(':').append(normalized);
        for(var c:plan.contexts()){
            var valueText=contextText(context.get(c.column()));
            if(valueText==null&&c.required())return new Resolution(null,null,"MISSING_CONTEXT");
            cacheKey.append('\0').append(c.column().length()).append(':').append(c.column()).append(valueText==null?-1:valueText.length()).append(':');
            if(valueText!=null)cacheKey.append(valueText);
        }
        return cached(new Key("entity",cacheKey.toString()),budget,metrics,()->{
            try(var work=new Work(budget,metrics)){
                var eligible=new LinkedHashSet<Term.Iri>();var seen=new HashSet<Term.Iri>();
                if(identifier!=null){if(eligible(identifier,context,work))eligible.add(identifier);}
                else for(var label:plan.labels()){
                    var match=new TextMatch(plan.referenceGraph(),label,text.value(),plan.language(),plan.folded());
                    try(var rows=reference.textSource(match).open(Map.of(),budget,metrics)){
                        while(rows.hasNext()){
                            var candidate=(Term)rows.next().values().get("entity");work.row(candidate);
                            if(candidate instanceof Term.Iri iri&&seen.add(iri)&&eligible(iri,context,work))eligible.add(iri);
                            if(eligible.size()>1)return new Resolution(null,null,"AMBIGUOUS");
                        }
                    }
                }
                return eligible.isEmpty()?new Resolution(null,null,"UNMATCHED"):new Resolution(eligible.iterator().next(),text.value(),"MATCHED");
            }
        });
    }
    private boolean eligible(Term.Iri entity,Map<String,GraphValue> context,Work work){
        for(var constraint:plan.constraints().entrySet())if(!has(entity,constraint.getKey(),constraint.getValue(),work))return false;
        if(!isType(entity,plan.entityType(),work))return false;
        for(var c:plan.contexts()){
            String value=contextText(context.get(c.column()));if(value==null){if(c.required())return false;continue;}
            Term.Iri target=entity;
            if(!c.projection().equals("@self")){
                var projection=plan.projections().stream().filter(p->p.column().equals(c.projection())).findFirst().orElseThrow();
                target=project(entity,projection,work.budget,work.metrics).entity();if(target==null)return false;
            }
            String expected=c.prefix()+value;boolean found=false;
            for(var predicate:c.predicate().map(List::of).orElse(plan.labels()))for(var term:objects(target,predicate,work)){
                if(term instanceof Term.Iri iri&&c.predicate().isPresent()&&iri.value().equals(expected))found=true;
                if(term instanceof Term.Literal literal&&(c.predicate().isPresent()||literal.language().orElse("").equals(plan.language()))
                        &&(c.folded(plan.folded())?TextMatch.fold(literal.lexical()).equals(TextMatch.fold(expected)):literal.lexical().equals(expected)))found=true;
            }
            if(!found)return false;
        }
        return true;
    }
    private static String contextText(GraphValue value){
        if(value==null||value==GraphValue.Null.INSTANCE)return null;
        String text=switch(value){
            case GraphValue.Text t->t.value();case GraphValue.Integer n->Long.toString(n.value());
            case GraphValue.Decimal n->n.lexical();case GraphValue.Floating n->Double.toString(n.value());case GraphValue.Bool b->Boolean.toString(b.value());
            default->throw new IllegalArgumentException("Context values must be scalar");
        };
        return text.isBlank()?null:text;
    }
    public Resolution project(Term.Iri entity,EnrichmentPlan.Projection projection,QueryBudget budget,QueryMetrics metrics){
        guard();budget.check();
        return cached(new Key("projection:"+projection.column(),entity.value()),budget,metrics,()->{
            try(var work=new Work(budget,metrics)){
                var pending=new ArrayDeque<Step>();var visited=new HashSet<Term.Iri>();var matches=new LinkedHashSet<Term.Iri>();
                pending.add(new Step(entity,0));visited.add(entity);
                while(!pending.isEmpty()){
                    work.budget.check();var step=pending.removeFirst();
                    if(step.depth()>0&&isType(step.entity(),projection.targetType(),work)){
                        matches.add(step.entity());if(matches.size()>1)return new Resolution(null,null,"AMBIGUOUS");continue;
                    }
                    for(var next:objects(step.entity(),projection.relation(),work))if(next instanceof Term.Iri iri&&visited.add(iri)){
                        if(step.depth()>=projection.maxDepth())throw new IllegalStateException("Enrichment traversal depth exceeded");
                        pending.add(new Step(iri,step.depth()+1));
                    }
                }
                if(matches.isEmpty())return new Resolution(null,null,"UNMATCHED");
                var target=matches.iterator().next();var labels=new HashSet<String>();
                // The first label predicate is canonical; aliases are only used during entity matching.
                for(var value:objects(target,plan.labels().getFirst(),work))if(value instanceof Term.Literal literal
                        &&literal.language().orElse("").equals(plan.language())&&literal.datatype().value().equals(plan.language().isEmpty()?"http://www.w3.org/2001/XMLSchema#string":"http://www.w3.org/1999/02/22-rdf-syntax-ns#langString"))labels.add(literal.lexical());
                return new Resolution(target,labels.size()==1?labels.iterator().next():null,labels.isEmpty()?"UNLABELLED":labels.size()==1?"MATCHED":"AMBIGUOUS_LABEL");
            }
        });
    }
    private boolean isType(Term.Iri entity,Term.Iri target,Work work){
        var pending=new ArrayDeque<Step>();var seen=new HashSet<Term.Iri>();
        for(var type:objects(entity,plan.typePredicate(),work))if(type instanceof Term.Iri iri){if(iri.equals(target))return true;if(seen.add(iri))pending.add(new Step(iri,0));}
        while(!pending.isEmpty()){
            var step=pending.removeFirst();work.budget.check();
            for(var type:objects(step.entity(),plan.subclassPredicate(),work))if(type instanceof Term.Iri iri){
                if(iri.equals(target))return true;
                if(seen.add(iri)){
                    if(step.depth()+1>=plan.typeDepth())throw new IllegalStateException("Enrichment type depth exceeded");
                    pending.add(new Step(iri,step.depth()+1));
                }
            }
        }
        return false;
    }
    private List<Term> objects(Term.Iri subject,Term.Iri predicate,Work work){
        var result=new ArrayList<Term>();
        try(var rows=reference.source(pattern(new Slot.Constant(subject),predicate,new Slot.Variable("value"))).open(Map.of(),work.budget,work.metrics)){
            while(rows.hasNext()){var value=(Term)rows.next().values().get("value");work.row(value);result.add(value);}
        }
        return result;
    }
    private boolean has(Term.Iri subject,Term.Iri predicate,Term object,Work work){
        try(var rows=reference.source(pattern(new Slot.Constant(subject),predicate,new Slot.Constant(object))).open(Map.of(),work.budget,work.metrics)){
            if(!rows.hasNext())return false;rows.next();work.row(object);return true;
        }
    }
    private Resolution cached(Key key,QueryBudget budget,QueryMetrics metrics,Supplier<Resolution> compute){
        budget.check();var hit=cache.get(key);if(hit!=null){metrics.increment(ENRICHMENT_CACHE_HITS);return hit.result();}
        metrics.increment(ENRICHMENT_RESOLUTIONS);var result=compute.get();guard();budget.check();
        if(result.status().startsWith("AMBIGUOUS"))metrics.increment(ENRICHMENT_AMBIGUOUS);
        if(result.status().equals("UNMATCHED"))metrics.increment(ENRICHMENT_UNMATCHED);
        long charge=512+2L*(key.operation().length()+key.value().length()+result.status().length()
                +(result.entity()==null?0:result.entity().value().length())+(result.label()==null?0:result.label().length()));
        if(pinned.isEmpty()||charge>plan.cacheBytes()){metrics.increment(ENRICHMENT_CACHE_BYPASSES);return result;}
        while(charge>plan.cacheBytes()-cacheBytes){var oldest=cache.pollFirstEntry();cacheBytes-=oldest.getValue().bytes();metrics.increment(ENRICHMENT_CACHE_EVICTIONS);}
        cache.put(key,new Entry(result,charge));cacheBytes+=charge;return result;
    }
    private final class Work implements AutoCloseable {
        final QueryBudget budget;final QueryMetrics metrics;long bytes;int rows;
        Work(QueryBudget budget,QueryMetrics metrics){this.budget=budget;this.metrics=metrics;}
        void row(Term value){
            budget.check();metrics.increment(ENRICHMENT_REFERENCE_ROWS);
            if(++rows>plan.maxVisited())throw new IllegalStateException("Enrichment reference work limit exceeded");
            long charge=RowMemory.estimate(new QueryRow(Map.of("reference",value)));
            if(charge>budget.memoryBytes()-metrics.retainedBytes())throw new IllegalStateException("Enrichment working-memory budget exceeded");
            metrics.retainedBytes(metrics.retainedBytes()+charge);bytes+=charge;
        }
        public void close(){metrics.retainedBytes(metrics.retainedBytes()-bytes);bytes=0;}
    }
    public void close(){closed=true;cache.clear();cacheBytes=0;}
}
