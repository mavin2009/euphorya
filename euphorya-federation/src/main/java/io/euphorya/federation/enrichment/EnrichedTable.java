package io.euphorya.federation.enrichment;

import io.euphorya.federation.internal.enrichment.ReferenceResolver;
import io.euphorya.model.*;
import io.euphorya.source.*;
import io.euphorya.source.support.SourceCursor;
import io.euphorya.source.support.AbstractTableSnapshot;
import io.euphorya.source.support.RowMemory;
import java.util.*;

/** Demand-driven virtual columns over a pinned imported graph. Original source bytes are never changed. */
public final class EnrichedTable implements TableSource {
    public interface EnrichedSnapshot extends TableSource.Snapshot {long cacheRetainedBytes();}
    private final TableSource source;
    private final RdfDataset reference;
    private final EnrichmentPlan plan;
    private final String sourceColumn;
    private final Map<String,String> contextColumns;
    private final Map<String,Type> schema;
    private final Set<String> iriColumns,derived;
    private final boolean valueIdentity;
    public EnrichedTable(TableSource source,RdfDataset reference,EnrichmentPlan plan){
        this.source=Objects.requireNonNull(source);this.reference=Objects.requireNonNull(reference);this.plan=Objects.requireNonNull(plan);
        var matching=source.schema().keySet().stream().filter(c->c.equalsIgnoreCase(plan.column())).toList();
        if(matching.size()!=1||source.schema().get(matching.getFirst())!=Type.TEXT)throw new IllegalArgumentException("Enrichment requires one matching text column: "+plan.column());
        var resolvedContext=new HashMap<String,String>();
        for(var context:plan.contexts()){
            var matches=source.schema().keySet().stream().filter(c->c.equalsIgnoreCase(context.column())).toList();
            if(matches.size()!=1)throw new IllegalArgumentException("Context requires one matching source column: "+context.column());
            resolvedContext.put(context.column(),matches.getFirst());
        }
        contextColumns=Map.copyOf(resolvedContext);
        sourceColumn=matching.getFirst();var columns=new LinkedHashMap<>(source.schema());var iris=new HashSet<>(source.iriColumns());
        add(columns,plan.column()+"_entity");add(columns,plan.column()+"_status");iris.add(plan.column()+"_entity");
        for(var projection:plan.projections()){
            add(columns,projection.column());add(columns,projection.column()+"_entity");add(columns,projection.column()+"_status");iris.add(projection.column()+"_entity");
        }
        schema=Map.copyOf(columns);iriColumns=Set.copyOf(iris);
        var extra=new HashSet<>(schema.keySet());extra.removeAll(source.schema().keySet());derived=Set.copyOf(extra);
        // A single-column relation has value identity: identical non-null values describe one graph node.
        valueIdentity=source.primaryKey().isEmpty()&&source.schema().size()==1;
    }
    private static void add(Map<String,Type> schema,String name){
        if(schema.keySet().stream().anyMatch(n->n.equalsIgnoreCase(name)))throw new IllegalArgumentException("Enrichment would overwrite source column: "+name);
        schema.put(name,Type.TEXT);
    }
    public Map<String,Type> schema(){return schema;}
    public Set<String> iriColumns(){return iriColumns;}
    public List<String> primaryKey(){return valueIdentity?List.of(sourceColumn):source.primaryKey();}
    public List<ForeignKey> foreignKeys(){return source.foreignKeys();}
    public long discoveryRows(){return source.discoveryRows();}
    public long discoveryBytes(){return source.discoveryBytes();}
    public EnrichedSnapshot open(QueryBudget budget){
        budget.check();var input=source.open(budget);
        try{return new View(input,new ReferenceResolver(reference,plan));}
        catch(RuntimeException|Error failure){try{input.close();}catch(RuntimeException cleanup){failure.addSuppressed(cleanup);}throw failure;}
    }
    private final class View extends AbstractTableSnapshot implements EnrichedSnapshot {
        private final TableSource.Snapshot input;private final ReferenceResolver resolver;
        private final String version=UUID.randomUUID().toString();
        View(TableSource.Snapshot input,ReferenceResolver resolver){super(EnrichedTable.this.schema);this.input=input;this.resolver=resolver;}
        public String version(){check();return version;}
        public Map<String,Type> schema(){return schema;}
        public Consistency consistency(){return input.consistency();}
        public Optional<DataVersion> dataVersion(){
            check();var data=input.dataVersion();var ref=resolver.dataVersion();
            return data.isPresent()&&ref.isPresent()?Optional.of(new DataVersion(version,List.of(data.get(),ref.get()))):Optional.empty();
        }
        public PlanningVersion planningVersion(){check();return new PlanningVersion(version,0,List.of(input.planningVersion(),resolver.planningVersion()));}
        public long estimatedRows(){return input.estimatedRows();}
        public Set<String> indexedColumns(){return input.indexedColumns();}
        public Set<String> lookupColumns(){return input.lookupColumns();}
        public double lookupSetupCost(String column){return input.lookupSetupCost(column);}
        public double estimatedLookupRows(String column){return input.estimatedLookupRows(column);}
        public IndexInfo indexInfo(){return input.indexInfo();}
        public AccessInfo accessInfo(){return input.accessInfo();}
        public long cacheRetainedBytes(){check();return resolver.cacheBytes();}
        public CloseableIterator<Map<String,GraphValue>> scan(Set<String> columns,Map<String,GraphValue> equalities,QueryBudget budget,QueryMetrics metrics){
            check();budget.check();var selected=Set.copyOf(columns);var bound=Map.copyOf(equalities);
            if(!schema.keySet().containsAll(selected)||!schema.keySet().containsAll(bound.keySet()))throw new IllegalArgumentException("Unknown enrichment column");
            var required=new HashSet<>(selected);required.addAll(bound.keySet());
            boolean enrich=required.stream().anyMatch(derived::contains);
            var pushed=new HashMap<>(bound);pushed.keySet().removeAll(derived);
            var sourceColumns=new HashSet<>(required);sourceColumns.removeAll(derived);
            if(enrich||valueIdentity)sourceColumns.add(sourceColumn);
            if(enrich)sourceColumns.addAll(contextColumns.values());
            return track(new SourceCursor<Map<String,GraphValue>>(budget,metrics){
                CloseableIterator<Map<String,GraphValue>> rows;final Set<GraphValue> seen=new HashSet<>();long bytes;
                protected Map<String,GraphValue> fetch(){
                    check();budget.check();resolver.dataVersion();
                    if(rows==null)rows=input.scan(sourceColumns,pushed,budget,metrics);
                    while(rows.hasNext()){
                        check();budget.check();var raw=rows.next();
                        if(valueIdentity){
                            var key=raw.getOrDefault(sourceColumn,GraphValue.Null.INSTANCE);
                            if(key==GraphValue.Null.INSTANCE||seen.contains(key))continue;
                            long charge=RowMemory.estimate(new QueryRow(Map.of("identity",key)));
                            if(charge>budget.memoryBytes()-metrics.retainedBytes())throw new IllegalStateException("Value identity memory budget exceeded");
                            metrics.retainedBytes(metrics.retainedBytes()+charge);bytes+=charge;seen.add(key);
                        }
                        var result=new HashMap<>(raw);
                        if(enrich){
                            var context=new HashMap<String,GraphValue>();contextColumns.forEach((requested,actual)->context.put(requested,raw.getOrDefault(actual,GraphValue.Null.INSTANCE)));
                            var resolution=resolver.resolve(raw.getOrDefault(sourceColumn,GraphValue.Null.INSTANCE),context,budget,metrics);
                            result.put(plan.column()+"_entity",entity(resolution));result.put(plan.column()+"_status",new GraphValue.Text(resolution.status()));
                            for(var projection:plan.projections())if(required.contains(projection.column())||required.contains(projection.column()+"_entity")||required.contains(projection.column()+"_status")){
                                var projected=resolution.entity()==null?new ReferenceResolver.Resolution(null,null,resolution.status()):resolver.project(resolution.entity(),projection,budget,metrics);
                                result.put(projection.column(),projected.label()==null?GraphValue.Null.INSTANCE:new GraphValue.Text(projected.label()));
                                result.put(projection.column()+"_entity",entity(projected));result.put(projection.column()+"_status",new GraphValue.Text(projected.status()));
                            }
                        }
                        if(!bound.entrySet().stream().allMatch(e->e.getValue().equals(result.get(e.getKey()))))continue;
                        result.keySet().retainAll(selected);return Map.copyOf(result);
                    }
                    return null;
                }
                protected void release(){try{if(rows!=null)rows.close();}finally{untrack(this);rows=null;seen.clear();metrics.retainedBytes(metrics.retainedBytes()-bytes);bytes=0;}}
            });
        }
        private GraphValue entity(ReferenceResolver.Resolution resolution){return resolution.entity()==null?GraphValue.Null.INSTANCE:new GraphValue.Text(resolution.entity().value());}
        protected void finish(){try{input.close();}finally{resolver.close();}}
    }
}
