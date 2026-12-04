package io.euphorya.federation.internal.rdf;
import io.euphorya.federation.internal.mapping.MappingValues;
import io.euphorya.source.support.SourceCursor;
import io.euphorya.federation.*;
import io.euphorya.algebra.*;
import io.euphorya.model.*;
import io.euphorya.source.*;
import java.util.*;
/** Streaming mapped triples unioned with native RDF, deduplicated before output projection. */
public final class VirtualRdfDataset implements RdfDataset {
    private record Branch(GraphMapping mapping,GraphMapping.Property property,TableSource.Snapshot table) {}
    private final String name,version=UUID.randomUUID().toString();
    private final List<Branch> branches;
    private final RdfDataset nativeDataset;
    private final List<TableSource.Snapshot> planningSources;
    public VirtualRdfDataset(String name,Catalog catalog,Map<FederatedSession.Table,TableSource.Snapshot> snapshots,RdfDataset nativeDataset) {
        this.name=name;this.nativeDataset=nativeDataset;
        if(nativeDataset!=null&&!nativeDataset.name().equals(name))throw new IllegalArgumentException("Native RDF dataset scope mismatch");
        var result=new ArrayList<Branch>();
        for(var m:catalog.mappings())if(m instanceof GraphMapping mapping) {
            if(mapping.graph() instanceof GraphScope.Named n && !(n.name() instanceof Slot.Constant))throw new UnsupportedOperationException("Mapped graph must be fixed");
            var table=snapshots.get(new FederatedSession.Table(mapping.sourceId(),mapping.relation()));
            for(var property:mapping.properties()) {
                var columns=new HashSet<>(mapping.identityColumns());columns.addAll(MappingValues.columns(mapping.subject()));columns.addAll(MappingValues.columns(property.object()));
                if(!table.schema().keySet().containsAll(columns))throw new IllegalArgumentException("Unknown RDF mapping column");
                result.add(new Branch(mapping,property,table));
            }
        }
        branches=List.copyOf(result);
        var seen = Collections.newSetFromMap(new IdentityHashMap<TableSource.Snapshot, Boolean>());
        planningSources = branches.stream().map(Branch::table).filter(seen::add).toList();
    }
    public String name(){return name;} public String version(){return version;}
    public PlanningVersion planningVersion() {
        var dependencies = new ArrayList<PlanningVersion>();
        planningSources.forEach(table -> dependencies.add(table.planningVersion()));
        if (nativeDataset != null) dependencies.add(nativeDataset.planningVersion());
        return new PlanningVersion(version, 0, dependencies);
    }
    /** Use exactly the same graph/predicate eligibility for dependency tracking and source access. */
    private static boolean contributes(Branch branch, LogicalPlan.Match pattern) {
        if (pattern.predicate() instanceof Slot.Constant c && !c.term().equals(branch.property().predicate())) return false;
        if (pattern.graph() instanceof GraphScope.Default) return branch.mapping().graph() instanceof GraphScope.Default;
        if (!(branch.mapping().graph() instanceof GraphScope.Named mapped)) return false;
        var requested = ((GraphScope.Named) pattern.graph()).name();
        return !(requested instanceof Slot.Constant constant) || constant.equals(mapped.name());
    }
    public PlanningVersion planningVersion(List<LogicalPlan.Match> patterns) {
        var selected = selected(patterns);
        var dependencies = new ArrayList<PlanningVersion>();
        planningSources.stream().filter(selected::contains).forEach(table -> dependencies.add(table.planningVersion()));
        if (nativeDataset != null && !patterns.isEmpty()) dependencies.add(nativeDataset.planningVersion(patterns));
        return new PlanningVersion(version, 0, dependencies);
    }
    private Set<TableSource.Snapshot> selected(List<LogicalPlan.Match> patterns) {
        var selected = Collections.newSetFromMap(new IdentityHashMap<TableSource.Snapshot, Boolean>());
        for (var branch : branches)
            if (patterns.stream().anyMatch(pattern -> contributes(branch, pattern))) selected.add(branch.table());
        return selected;
    }
    public Optional<DataVersion> dataVersion(List<LogicalPlan.Match> patterns) {
        var dependencies = new ArrayList<DataVersion>(); var selected = selected(patterns);
        for (var table : planningSources) if (selected.contains(table)) {
            var value = table.dataVersion(); if (value.isEmpty()) return Optional.empty(); dependencies.add(value.get());
        }
        if (nativeDataset != null && !patterns.isEmpty()) {
            var value = nativeDataset.dataVersion(patterns); if (value.isEmpty()) return Optional.empty(); dependencies.add(value.get());
        }
        return Optional.of(new DataVersion(version, dependencies));
    }
    public ScanSource source(LogicalPlan.Match pattern) {
        var selected=branches.stream().filter(b -> contributes(b, pattern)).toList();
        var nativeScan=nativeDataset==null?null:nativeDataset.source(pattern);
        var variables=new HashSet<String>();for(var slot:List.of(pattern.subject(),pattern.predicate(),pattern.object()))if(slot instanceof Slot.Variable v)variables.add(v.name());
        if(pattern.graph() instanceof GraphScope.Named n && n.name() instanceof Slot.Variable v)variables.add(v.name());
        var schema=Set.copyOf(variables);
        long rows=Math.min(1_000_000_000L,selected.stream().mapToLong(b->estimatedRows(b,pattern)).sum()+(nativeScan==null?0:nativeScan.statistics().estimatedRows()));
        var ndv=new HashMap<String,Double>();schema.forEach(v->ndv.put(v,(double)rows));
        var indexed=new HashSet<String>();var lookupCosts=new HashMap<String,Double>();var setupCosts=new HashMap<String,Double>();
        for(var slot:List.of(pattern.subject(),pattern.object()))if(slot instanceof Slot.Variable v) {
            boolean subject=slot==pattern.subject();
            if((!selected.isEmpty()||nativeScan!=null)&&selected.stream().allMatch(b->hasIndex(b,subject))
                    &&(nativeScan==null||nativeScan.statistics().estimatedRows()==0||nativeScan.lookupVariables().contains(v.name()))) {
                indexed.add(v.name());
                double cost=selected.stream().mapToDouble(b->3+lookupRows(b,subject)).sum();
                if(nativeScan!=null&&nativeScan.statistics().estimatedRows()>0)cost+=nativeScan.lookupCost(v.name());
                lookupCosts.merge(v.name(),cost,Math::min);
                double setup=selected.stream().mapToDouble(b->lookupSetup(b,subject)).sum();
                if(nativeScan!=null&&nativeScan.statistics().estimatedRows()>0)setup+=nativeScan.lookupSetupCost(v.name());
                setupCosts.merge(v.name(),setup,Math::max);
            }
        }
        return new ScanSource() {
            public Set<String> variables(){return schema;}
            public Set<String> lookupVariables(){return Set.copyOf(indexed);}
            public double lookupCost(String variable){return lookupCosts.getOrDefault(variable,ScanSource.super.lookupCost(variable));}
            public double lookupSetupCost(String variable){return setupCosts.getOrDefault(variable,0d);}
            public Statistics statistics(){return new Statistics(rows,ndv);}
            public double scanCost(){return 1+selected.stream().mapToDouble(b->{
                var bound=constantBindings(b,pattern);if(bound==null)return 0;
                return bound.keySet().stream().filter(b.table().indexedColumns()::contains).mapToDouble(c->3+b.table().estimatedLookupRows(c)).min().orElse(b.table().estimatedRows());
            }).sum()+(nativeScan==null?0:nativeScan.scanCost());}
            public int maxBatchSize(){return nativeScan==null&&selected.size()==1
                    ?selected.getFirst().table().batchAccess().maxRequestsPerRead():1;}
            public double batchLookupCost(String variable){return maxBatchSize()>1
                    ?3+maxBatchSize()*Math.max(0,lookupCost(variable)-3):lookupCost(variable);}
            public CloseableIterator<ScanSource.ProbeRow> openBatch(List<Map<String,QueryValue>> probes,QueryBudget budget,QueryMetrics metrics) {
                if(maxBatchSize()==1)return ScanSource.super.openBatch(probes,budget,metrics);
                var request=new io.euphorya.source.support.ScanBatchRequest(probes,schema,budget,metrics);
                try {
                    var current=selected.getFirst();
                    var pushed=new ArrayList<Map<String,GraphValue>>();var ordinals=new ArrayList<Integer>();
                    for(int i=0;i<request.probes().size();i++) {
                        var bound=request.probes().get(i);
                        if(bound.values().stream().anyMatch(v->!(v instanceof Term)))throw new IllegalArgumentException("RDF bindings required");
                        var equality=new HashMap<String,GraphValue>();
                        if(!MappingValues.bind(current.mapping().subject(),value(pattern.subject(),bound),current.table().schema(),equality)
                                ||!MappingValues.bind(current.property().object(),value(pattern.object(),bound),current.table().schema(),equality))continue;
                        if(equality.isEmpty()) {
                            request.close();return ScanSource.super.openBatch(probes,budget,metrics);
                        }
                        pushed.add(Map.copyOf(equality));ordinals.add(i);
                    }
                    var required=new HashSet<>(current.mapping().identityColumns());
                    required.addAll(MappingValues.columns(current.mapping().subject()));required.addAll(MappingValues.columns(current.property().object()));
                    return new SourceCursor<ScanSource.ProbeRow>(budget,metrics) {
                        CloseableIterator<TableSource.ProbeRow> input;
                        final Set<ScanSource.ProbeRow> seen=new HashSet<>();long bytes;
                        protected ScanSource.ProbeRow fetch() {
                            if(pushed.isEmpty())return null;
                            if(input==null)input=current.table().scanBatch(required,pushed,budget,metrics);
                            while(input.hasNext()) {
                                budget.check();var candidate=input.next();
                                if(candidate.requestIndex()>=ordinals.size())throw new IllegalStateException("Invalid table batch ordinal");
                                int ordinal=ordinals.get(candidate.requestIndex());var values=candidate.values();
                                MappingValues.keys(current.mapping().identityColumns(),values);
                                Term subject=MappingValues.term(current.mapping().subject(),values),object=MappingValues.term(current.property().object(),values);
                                if(subject==null||object==null)continue;
                                var graph=current.mapping().graph() instanceof GraphScope.Named n?Optional.of(((Slot.Constant)n.name()).term()):Optional.<Term>empty();
                                var row=match(pattern,new Quad(graph,subject,current.property().predicate(),object),request.probes().get(ordinal));
                                if(row==null)continue;
                                var result=new ScanSource.ProbeRow(ordinal,row);if(seen.contains(result))continue;
                                long charge=64+io.euphorya.source.support.RowMemory.estimate(row);
                                if(charge>budget.memoryBytes()-metrics.retainedBytes())throw new IllegalStateException("Virtual RDF batch dedup budget exceeded");
                                metrics.retainedBytes(metrics.retainedBytes()+charge);bytes+=charge;seen.add(result);return result;
                            }
                            return null;
                        }
                        protected void release() {
                            try {if(input!=null)input.close();}
                            finally {input=null;seen.clear();pushed.clear();ordinals.clear();metrics.retainedBytes(metrics.retainedBytes()-bytes);bytes=0;request.close();}
                        }
                    };
                } catch(RuntimeException|Error failure) {request.close();throw failure;}
            }
            public CloseableIterator<QueryRow> open(Map<String,QueryValue> bindings,QueryBudget budget,QueryMetrics metrics) {
                var bound=Map.copyOf(bindings);if(!schema.containsAll(bound.keySet())||bound.values().stream().anyMatch(v->!(v instanceof Term)))throw new IllegalArgumentException("RDF bindings required");
                return new SourceCursor<QueryRow>(budget,metrics) {
                    final Set<QueryRow> seen=new HashSet<>();long bytes;int branch;
                    boolean nativeDone=nativeScan==null;CloseableIterator<QueryRow> nativeRows;
                    CloseableIterator<Map<String,GraphValue>> tableRows;Branch current;
                    protected QueryRow fetch() {
                        while(true) {
                            budget.check(); QueryRow row=null;
                            if(!nativeDone) {
                                if(nativeRows==null)nativeRows=nativeScan.open(bound,budget,metrics);
                                if(nativeRows.hasNext())row=nativeRows.next();else {nativeRows.close();nativeRows=null;nativeDone=true;continue;}
                            }else {
                                if(tableRows==null) {
                                    if(branch==selected.size())return null; current=selected.get(branch++);
                                    var required=new HashSet<>(current.mapping().identityColumns());required.addAll(MappingValues.columns(current.mapping().subject()));required.addAll(MappingValues.columns(current.property().object()));
                                    var pushed=new HashMap<String,GraphValue>();
                                    if(!MappingValues.bind(current.mapping().subject(),value(pattern.subject(),bound),current.table().schema(),pushed)
                                            ||!MappingValues.bind(current.property().object(),value(pattern.object(),bound),current.table().schema(),pushed))continue;
                                    tableRows=current.table().scan(required,pushed,budget,metrics);
                                }
                                if(!tableRows.hasNext()){tableRows.close();tableRows=null;continue;}
                                var values=tableRows.next();MappingValues.keys(current.mapping().identityColumns(),values);
                                Term subject=MappingValues.term(current.mapping().subject(),values),object=MappingValues.term(current.property().object(),values);
                                if(subject==null||object==null)continue;
                                var graph=current.mapping().graph() instanceof GraphScope.Named n?Optional.of(((Slot.Constant)n.name()).term()):Optional.<Term>empty();
                                var quad=new Quad(graph,subject,current.property().predicate(),object);row=match(pattern,quad,bound);if(row==null)continue;
                            }
                            if(seen.contains(row))continue;
                            long charge=128L+256L*row.values().size()+2L*row.toString().length();
                            if(charge>budget.memoryBytes()-metrics.retainedBytes())throw new IllegalStateException("Virtual RDF dedup budget exceeded");
                            metrics.retainedBytes(metrics.retainedBytes()+charge);bytes+=charge;seen.add(row);return row;
                        }
                    }
                    protected void release(){try{if(nativeRows!=null)nativeRows.close();}finally{try{if(tableRows!=null)tableRows.close();}finally{seen.clear();metrics.retainedBytes(metrics.retainedBytes()-bytes);bytes=0;}}}
                };
            }
        };
    }
    private static Map<String,GraphValue> constantBindings(Branch b,LogicalPlan.Match pattern){
        var bound=new HashMap<String,GraphValue>();
        if(!MappingValues.bind(b.mapping().subject(),value(pattern.subject(),Map.of()),b.table().schema(),bound)
                ||!MappingValues.bind(b.property().object(),value(pattern.object(),Map.of()),b.table().schema(),bound))return null;
        return bound;
    }
    private static long estimatedRows(Branch b,LogicalPlan.Match pattern){
        var bound=constantBindings(b,pattern);if(bound==null)return 0;
        double rows=b.table().estimatedRows();
        for(String c:bound.keySet())if(b.table().lookupColumns().contains(c))rows=Math.min(rows,b.table().estimatedLookupRows(c));
        return (long)Math.ceil(rows);
    }
    private static Set<String> indexedKeys(Branch branch,boolean subject) {
        var keys=new HashSet<>(MappingValues.reversibleColumns(subject?branch.mapping().subject():branch.property().object()));
        keys.retainAll(branch.table().lookupColumns());return keys;
    }
    private static boolean hasIndex(Branch branch,boolean subject){return !indexedKeys(branch,subject).isEmpty();}
    private static double lookupSetup(Branch branch,boolean subject){return indexedKeys(branch,subject).stream().mapToDouble(branch.table()::lookupSetupCost).max().orElse(0);}
    private static double lookupRows(Branch branch,boolean subject){return indexedKeys(branch,subject).stream().mapToDouble(branch.table()::estimatedLookupRows).min().orElse(branch.table().estimatedRows());}
    private static Term value(Slot slot,Map<String,QueryValue> bindings){return slot instanceof Slot.Constant c?c.term():(Term)bindings.get(((Slot.Variable)slot).name());}
    private static boolean bind(Slot slot,Term value,Map<String,QueryValue> row) {if(slot instanceof Slot.Constant c)return c.term().equals(value);var old=row.putIfAbsent(((Slot.Variable)slot).name(),value);return old==null||old.equals(value);}
    private static QueryRow match(LogicalPlan.Match p,Quad q,Map<String,QueryValue> bindings) {
        if(p.graph() instanceof GraphScope.Default&&q.graph().isPresent()||p.graph() instanceof GraphScope.Named&&q.graph().isEmpty())return null;
        var row=new HashMap<>(bindings);
        if(!bind(p.subject(),q.subject(),row)||!bind(p.predicate(),q.predicate(),row)||!bind(p.object(),q.object(),row))return null;
        if(p.graph() instanceof GraphScope.Named n&&!bind(n.name(),q.graph().orElseThrow(),row))return null;
        return new QueryRow(row);
    }
}
