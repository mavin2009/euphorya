package io.euphorya.rdf.store.internal.index;

import io.euphorya.algebra.*;
import io.euphorya.model.*;
import io.euphorya.rdf.store.internal.RdfsClosure;
import io.euphorya.rdf.store.internal.RdfCodec;
import io.euphorya.source.*;
import io.euphorya.source.support.SourceCursor;
import io.euphorya.storage.KeyValueStore;
import java.nio.ByteBuffer;
import java.util.*;
import static io.euphorya.rdf.store.internal.index.IndexLayout.*;
import static io.euphorya.source.QueryMetrics.Counter.*;

/** One repeatable storage transaction. Lookups seek persisted indexes; opening never scans RDF. */
public final class IndexedReadView implements RdfDataset,AutoCloseable {
    private final KeyValueStore.Transaction tx;
    private final Metadata metadata;
    private final QueryBudget snapshotBudget;
    private final TermDictionary dictionary;
    private final String version;
    private final Thread owner=Thread.currentThread();
    private final Set<CloseableIterator<?>> active=new HashSet<>();
    private final LinkedHashMap<String,IndexStatistics> statistics=new LinkedHashMap<>(16,.75f,true);
    private boolean closed;
    public IndexedReadView(KeyValueStore.Transaction tx,Metadata metadata,String identity,QueryBudget budget){
        if(budget.memoryBytes()<4096)throw new RdfGraphStore.LimitExceeded("Read-view memory budget too small");
        this.tx=tx;this.metadata=metadata;this.snapshotBudget=budget;dictionary=new TermDictionary(tx,budget);version=identity+":"+metadata.revision;
    }
    private void check(){
        if(Thread.currentThread()!=owner)throw new IllegalStateException("RDF view is thread confined");
        if(closed)throw new IllegalStateException("RDF snapshot closed");snapshotBudget.check();
    }
    public String name(){check();return "default";}
    public String version(){check();return version;}
    public Optional<DataVersion> dataVersion(List<LogicalPlan.Match> patterns){check();return Optional.of(DataVersion.snapshot(version));}
    public long revision(){return metadata.revision;}
    private IndexStatistics statistics(long graph,long predicate){
        byte[] key=predicate>=0?(graph>=0?key(GRAPH_PREDICATE_COUNT,graph,predicate):key(PREDICATE_COUNT,predicate)):key(GRAPH_COUNT,graph);
        String cacheKey=HexFormat.of().formatHex(key);var cached=statistics.get(cacheKey);if(cached!=null)return cached;
        var result=tx.get(key).map(IndexStatistics::decode).orElseGet(IndexStatistics::new);
        int limit=(int)Math.max(1,Math.min(256,snapshotBudget.memoryBytes()/1024));
        if(statistics.size()>=limit)statistics.pollFirstEntry();statistics.put(cacheKey,result);return result;
    }
    private record Range(byte[] lower,byte[] upper,boolean empty){}
    private Range range(long[] values,boolean namedOnly){
        if(namedOnly&&metadata.graphs==1)return new Range(new byte[]{0},new byte[]{0},true);
        for(long value:values)if(value==-2)return new Range(new byte[]{0},new byte[]{0},true);
        int best=0,length=-1;
        for(int order=0;order<ORDERS.length;order++){
            int prefix=0;for(int component:ORDERS[order]){if(values[component]<0)break;prefix++;}
            if(prefix>length){length=prefix;best=order;}
        }
        if(length==0&&namedOnly)return new Range(key(index(0),1),new byte[]{index(1)},metadata.graphs==1);
        var prefix=ByteBuffer.allocate(1+8*length).put(index(best));
        for(int i=0;i<length;i++)prefix.putLong(values[ORDERS[best][i]]);
        return new Range(prefix.array(),upper(prefix.array()),namedOnly&&values[0]==0);
    }
    private long id(Term term){long id=dictionary.find(term);return id<0?-2:id;}
    private long[] bindings(LogicalPlan.Match pattern,Map<String,QueryValue> supplied){
        var result=new long[]{-1,-1,-1,-1};
        result[0]=pattern.graph() instanceof GraphScope.Default?0:value(((GraphScope.Named)pattern.graph()).name(),supplied);
        result[1]=value(pattern.subject(),supplied);result[2]=value(pattern.predicate(),supplied);result[3]=value(pattern.object(),supplied);return result;
    }
    private long value(Slot slot,Map<String,QueryValue> supplied){
        if(slot instanceof Slot.Constant c)return id(c.term());
        var value=supplied.get(((Slot.Variable)slot).name());if(value==null)return -1;
        if(!(value instanceof Term term))throw new IllegalArgumentException("RDF bindings required");return id(term);
    }
    public ScanSource source(LogicalPlan.Match pattern){
        check();var variables=new TreeSet<String>();Slot[] slots={pattern.graph() instanceof GraphScope.Named n?n.name():null,pattern.subject(),pattern.predicate(),pattern.object()};
        for(var slot:slots)if(slot instanceof Slot.Variable v)variables.add(v.name());
        int[] duplicateOf={-1,-1,-1,-1};
        for(int i=0;i<4;i++)if(slots[i] instanceof Slot.Variable)
            for(int j=0;j<i;j++)if(slots[i].equals(slots[j])){duplicateOf[i]=j;break;}
        var schema=Set.copyOf(variables);boolean named=pattern.graph() instanceof GraphScope.Named;
        long[] fixed=bindings(pattern,Map.of());var range=range(fixed,named);
        var scope=statistics(fixed[0]>=0?fixed[0]:-1,fixed[2]>=0?fixed[2]:-1);
        double fallbackRows=scope.rows;
        if(fixed[1]>=0)fallbackRows/=Math.max(1,scope.distinct(1));
        if(fixed[3]>=0)fallbackRows/=Math.max(1,scope.distinct(3));
        if(fixed[0]>=0&&fixed[1]>=0&&fixed[2]>=0&&fixed[3]>=0)fallbackRows=Math.min(1,fallbackRows);
        long estimate=range.empty()?0:tx.rangeCardinality(range.lower(),range.upper()).orElse((long)Math.ceil(fallbackRows));
        var ndv=new HashMap<String,Double>();
        for(int i=0;i<slots.length;i++)if(slots[i] instanceof Slot.Variable v)
            ndv.merge(v.name(),Math.min(estimate,i==0?metadata.graphs:scope.distinct(i)),Math::min);
        var stats=new ScanSource.Statistics(estimate,ndv);
        return new ScanSource(){
            public Set<String> variables(){check();return schema;}
            public Set<String> lookupVariables(){check();return schema;}
            public Statistics statistics(){check();return stats;}
            public double lookupCost(String variable){check();return 3+stats.estimatedRows()/Math.max(1,stats.distinct().getOrDefault(variable,1d));}
            public double scanCost(){check();return 3+stats.estimatedRows();}
            public CloseableIterator<QueryRow> open(Map<String,QueryValue> supplied,QueryBudget budget,QueryMetrics metrics){
                check();budget.check();var bound=Map.copyOf(supplied);
                if(!schema.containsAll(bound.keySet())||bound.values().stream().anyMatch(v->!(v instanceof Term)))throw new IllegalArgumentException("Invalid RDF bindings");
                var values=bindings(pattern,bound);var access=range(values,named);
                metrics.increment(bound.isEmpty()?SCANS:LOOKUPS);
                var cursor=new SourceCursor<QueryRow>(budget,metrics){
                    CloseableIterator<KeyValueStore.Entry> input;
                    protected QueryRow fetch(){
                        check();budget.check();if(access.empty())return null;
                        if(input==null)input=tx.range(access.lower(),access.upper());
                        while(input.hasNext()){
                            budget.check();var entry=input.next();long[] quad=decodeKey(entry.key());metrics.increment(EXAMINED);
                            if(named&&quad[0]==0)continue;
                            boolean match=true;for(int i=0;i<4;i++)if(values[i]>=0&&values[i]!=quad[i]){match=false;break;}
                            if(!match)continue;
                            for(int i=0;i<4;i++)if(duplicateOf[i]>=0&&quad[i]!=quad[duplicateOf[i]]){match=false;break;}
                            if(!match)continue;
                            var row=new HashMap<String,QueryValue>();
                            if(entry.value().length>0){
                                var decoded=(Quad)RdfCodec.decode(entry.value());
                                Term[] terms={decoded.graph().orElse(null),decoded.subject(),decoded.predicate(),decoded.object()};
                                for(int i=0;i<4;i++)if(duplicateOf[i]<0&&slots[i] instanceof Slot.Variable v)row.put(v.name(),terms[i]);
                            }else for(int i=0;i<4;i++)if(duplicateOf[i]<0&&slots[i] instanceof Slot.Variable v)row.put(v.name(),dictionary.term(quad[i]));
                            metrics.increment(SCAN_ROWS);metrics.add(SCAN_VALUES,row.size());return new QueryRow(row);
                        }
                        return null;
                    }
                    protected void release(){try{if(input!=null)input.close();}finally{active.remove(this);input=null;}}
                };
                active.add(cursor);return cursor;
            }
        };
    }
    public Optional<ScanSource> orderedSource(LogicalPlan.Match pattern,List<SolutionModifier.Key> keys,List<RdfExpression> filters){
        check();var format=tx.get(FORMAT).orElseThrow();if((!Arrays.equals(format,new byte[]{3})&&!Arrays.equals(format,new byte[]{4}))||keys.isEmpty()||keys.size()>3)return Optional.empty();
        Slot[] slots={pattern.subject(),pattern.predicate(),pattern.object()};
        if(Arrays.stream(slots).anyMatch(s->!(s instanceof Slot.Variable))||Arrays.stream(slots).distinct().count()!=3)return Optional.empty();
        for(int i=0;i<keys.size();i++)if(!keys.get(i).ascending()||!(keys.get(i).expression() instanceof RdfExpression.Variable v)||!v.name().equals(((Slot.Variable)slots[i]).name()))return Optional.empty();
        String object=((Slot.Variable)pattern.object()).name();
        if(filters.stream().noneMatch(f->requiresIri(f,object)))return Optional.empty();
        long graph;
        if(pattern.graph() instanceof GraphScope.Default)graph=0;
        else if(((GraphScope.Named)pattern.graph()).name() instanceof Slot.Constant c)graph=id(c.term());
        else return Optional.empty();
        var standard=source(pattern);var schema=standard.variables();byte[] lo=key(LexicalIndex.PREFIX,Math.max(0,graph)),hi=upper(lo);long graphId=graph;
        return Optional.of(new ScanSource(){
            public Set<String> variables(){return schema;}
            public Set<String> lookupVariables(){return Set.of();}
            public Statistics statistics(){return standard.statistics();}
            public CloseableIterator<QueryRow> open(Map<String,QueryValue> bindings,QueryBudget budget,QueryMetrics metrics){
                check();if(!bindings.isEmpty())throw new IllegalArgumentException("Ordered scans do not accept probes");
                metrics.increment(SCANS);
                var cursor=new SourceCursor<QueryRow>(budget,metrics){
                    CloseableIterator<KeyValueStore.Entry> input;
                    protected QueryRow fetch(){
                        check();budget.check();if(graphId<0)return null;
                        if(input==null)input=tx.range(lo,hi);if(!input.hasNext())return null;
                        var ids=decodeKey(input.next().value());metrics.increment(EXAMINED);
                        var values=new HashMap<String,QueryValue>();for(int i=0;i<3;i++)values.put(((Slot.Variable)slots[i]).name(),dictionary.term(ids[i+1]));
                        metrics.increment(SCAN_ROWS);metrics.add(SCAN_VALUES,3);return new QueryRow(values);
                    }
                    protected void release(){try{if(input!=null)input.close();}finally{active.remove(this);}}
                };active.add(cursor);return cursor;
            }
        });
    }
    private static boolean requiresIri(RdfExpression expression,String variable){
        if(!(expression instanceof RdfExpression.Call c))return false;
        return c.op()==RdfExpression.Op.IS_IRI&&c.arguments().getFirst().equals(new RdfExpression.Variable(variable))
            ||c.op()==RdfExpression.Op.AND&&c.arguments().stream().anyMatch(e->requiresIri(e,variable));
    }
    public List<Quad> quads(){
        return new AbstractList<>(){
            List<Quad> materialized;
            private List<Quad> materialize(){
                check();if(materialized!=null)return materialized;
                if(metadata.quads>Integer.MAX_VALUE||metadata.quads>snapshotBudget.memoryBytes()/768)throw new RdfGraphStore.LimitExceeded("Whole-store materialization exceeds query budget");
                var result=new ArrayList<Quad>();long bytes=0;
                try(var rows=tx.range(new byte[]{index(0)},new byte[]{index(1)})){
                    while(rows.hasNext()){
                        snapshotBudget.check();var quad=quad(decodeKey(rows.next().key()));bytes+=RdfsClosure.charge(quad);
                        if(bytes>snapshotBudget.memoryBytes())throw new RdfGraphStore.LimitExceeded("Whole-store materialization exceeds query budget");result.add(quad);
                    }
                }
                materialized=List.copyOf(result);return materialized;
            }
            public int size(){check();return (int)Math.min(Integer.MAX_VALUE,metadata.quads);}
            public Quad get(int index){return materialize().get(index);}
            public Iterator<Quad> iterator(){return materialize().iterator();}
            public Object[] toArray(){return materialize().toArray();}
            public <T>T[] toArray(T[] array){return materialize().toArray(array);}
        };
    }
    private Quad quad(long[] q){return new Quad(q[0]==0?Optional.empty():Optional.of(dictionary.term(q[0])),dictionary.term(q[1]),(Term.Iri)dictionary.term(q[2]),dictionary.term(q[3]));}
    public Set<Optional<Term.Iri>> graphs(){
        return new AbstractSet<>(){
            public int size(){check();return (int)Math.min(Integer.MAX_VALUE,metadata.graphs);}
            public boolean contains(Object value){
                check();if(!(value instanceof Optional<?> graph))return false;if(graph.isEmpty())return true;
                if(!(graph.get() instanceof Term.Iri iri))return false;long id=dictionary.find(iri);return id>0&&tx.get(key(GRAPH,id)).isPresent();
            }
            public Iterator<Optional<Term.Iri>> iterator(){
                check();var cursor=tx.range(new byte[]{GRAPH},new byte[]{(byte)(GRAPH+1)});
                return new Iterator<>(){
                    public boolean hasNext(){check();return cursor.hasNext();}
                    public Optional<Term.Iri> next(){check();long id=ByteBuffer.wrap(cursor.next().key(),1,8).getLong();return id==0?Optional.empty():Optional.of((Term.Iri)dictionary.term(id));}
                };
            }
        };
    }
    public void close(){
        if(Thread.currentThread()!=owner)throw new IllegalStateException("RDF view is thread confined");if(closed)return;
        RuntimeException failure=null;
        try{for(var cursor:List.copyOf(active))try{cursor.close();}catch(RuntimeException e){if(failure==null)failure=e;else failure.addSuppressed(e);}}
        finally{closed=true;dictionary.close();statistics.clear();try{tx.close();}catch(RuntimeException e){if(failure==null)failure=e;else failure.addSuppressed(e);}}
        if(failure!=null)throw failure;
    }
}
