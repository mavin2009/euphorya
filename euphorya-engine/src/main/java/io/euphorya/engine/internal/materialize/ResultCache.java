package io.euphorya.engine.internal.materialize;

import io.euphorya.algebra.QueryRequest;
import io.euphorya.engine.*;
import io.euphorya.model.*;
import io.euphorya.runtime.QueryExecution;
import io.euphorya.source.*;
import io.euphorya.source.support.RowMemory;
import io.euphorya.source.support.SourceCursor;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import static io.euphorya.source.QueryMetrics.Counter.*;

/** One accounting owner for cached, leased, retired and in-construction result state. */
public final class ResultCache implements AutoCloseable {
    private record Key(QueryRequest request, DataVersion version) {}
    private record Flight(CompletableFuture<Void> ready, long reservation, long epoch) {}
    private static final class Entry {
        final Key key; final Set<String> variables; final long created = System.nanoTime();
        List<QueryRow> rows; final Map<String,Map<QueryValue,List<Integer>>> indexes = new HashMap<>();
        long bytes; int pins; boolean cached;
        Entry(Key key, Set<String> variables, List<QueryRow> rows, long bytes) {
            this.key=key;this.variables=Set.copyOf(variables);this.rows=rows;this.bytes=bytes;
        }
    }
    private final MaterializationPolicy policy;
    private final LinkedHashMap<Key,Entry> entries = new LinkedHashMap<>(16, .75f, true);
    private final Map<Key,Flight> flights = new HashMap<>();
    private long retained, reserved, peak, epoch, pins, hits, builds, evictions, rejections;
    private long indexBuilds, indexFallbacks, indexLookups, examined;
    private int waiting;
    private boolean closed;
    public ResultCache(MaterializationPolicy policy) { this.policy=Objects.requireNonNull(policy); }
    private void check() { if(closed)throw new IllegalStateException("Materialized query cache closed"); }
    private MaterializationCapacityException rejected(String message) { rejections++;return new MaterializationCapacityException(message); }
    private void peak() { peak=Math.max(peak,retained+reserved); }
    private void dispose(Entry entry) { retained-=entry.bytes;entry.rows=List.of();entry.indexes.clear();entry.bytes=0; }
    private void retire(Entry entry) { entry.cached=false;evictions++;if(entry.pins==0)dispose(entry); }
    private void expire() {
        var iterator=entries.values().iterator();long now=System.nanoTime();
        while(iterator.hasNext()){var e=iterator.next();if(now-e.created>=policy.retention().toNanos()){iterator.remove();retire(e);}}
    }
    private boolean evictOne() {
        var iterator=entries.values().iterator();
        while(iterator.hasNext()){var e=iterator.next();if(e.pins==0){iterator.remove();retire(e);return true;}}
        return false;
    }
    private boolean room(long bytes) {
        while(bytes>policy.maxBytes()-retained-reserved)if(!evictOne())return false;
        return true;
    }
    private void pin(Entry e) { e.pins++;pins++; }
    private synchronized void release(Entry e) { e.pins--;pins--;if(e.pins==0&&!e.cached)dispose(e); }
    private static long versionBytes(DataVersion v,int depth) {
        if(depth>64)throw new IllegalArgumentException("Data version nesting exceeds 64");
        long bytes=128L+2L*v.snapshot().length();
        for(var child:v.dependencies())bytes=Math.addExact(bytes,versionBytes(child,depth+1));return bytes;
    }
    private static long keyBytes(Key key,Set<String> variables) {
        long bytes=512L+2L*key.request().text().length()+2L*key.request().graph().length()
                +2L*key.request().baseIri().orElse("").length()+versionBytes(key.version(),0);
        for(var variable:variables)bytes+=96L+2L*variable.length();return bytes;
    }
    public Handle acquire(QueryRequest request,DataVersion version,Set<String> variables,
            Supplier<QueryExecution> execute,Runnable validate,QueryBudget budget) {
        var key=new Key(request,version);long base=keyBytes(key,variables);
        while(true) {
            budget.check();validate.run();Flight flight;boolean owner;
            synchronized(this) {
                check();expire();var found=entries.get(key);
                if(found!=null){pin(found);hits++;return new Handle(found,validate);}
                flight=flights.get(key);owner=flight==null;
                if(owner) {
                    long allowance=Math.min(policy.maxEntryBytes(),budget.memoryBytes());
                    if(base>allowance)throw rejected("Materialized query metadata exceeds entry budget");
                    if(flights.size()>=policy.maxConcurrentBuilds())throw rejected("Materialization build capacity exhausted");
                    while(entries.size()+flights.size()>=policy.maxEntries())if(!evictOne())throw rejected("Close materialized leases before building more results");
                    if(!room(allowance))throw rejected("Materialization memory capacity exhausted; close leases or use streaming execution");
                    flight=new Flight(new CompletableFuture<>(),allowance,epoch);flights.put(key,flight);reserved+=allowance;builds++;peak();
                } else {
                    if(waiting>=policy.maxWaiters())throw rejected("Materialization wait capacity exhausted");waiting++;
                }
            }
            if(!owner) {
                try {
                    while(true){budget.check();try{flight.ready().get(25,TimeUnit.MILLISECONDS);break;}catch(TimeoutException retry){/* cooperative deadline */}}
                } catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException("Materialization wait interrupted",interrupted);}
                catch(ExecutionException failure){if(failure.getCause() instanceof RuntimeException error)throw error;throw new IllegalStateException(failure.getCause());}
                finally{synchronized(this){waiting--;}}
                continue; // Never retain an unaccounted entry through a completion future.
            }
            try {
                var rows=new ArrayList<QueryRow>();long bytes=base;
                try(var execution=execute.get()) {
                    while(execution.hasNext()) {
                        budget.check();var row=execution.next();
                        if(!variables.containsAll(row.values().keySet()))throw new IllegalStateException("Result variables differ from projection");
                        long charge=Math.addExact(32L,RowMemory.estimate(row));
                        if(rows.size()>=policy.maxRows()||charge>flight.reservation()-bytes)
                            throw new MaterializationCapacityException("Complete result exceeds materialization row/byte limit; use streaming execution");
                        bytes+=charge;rows.add(row);
                    }
                }
                budget.check();validate.run();var entry=new Entry(key,variables,List.copyOf(rows),bytes);
                synchronized(this) {
                    check();if(flight.epoch()!=epoch)throw new IllegalStateException("Materialization invalidated during build");
                    reserved-=flight.reservation();flights.remove(key);retained+=bytes;entry.cached=true;entries.put(key,entry);pin(entry);peak();
                    flight.ready().complete(null);return new Handle(entry,validate);
                }
            } catch(RuntimeException|Error failure) {
                synchronized(this){if(flights.remove(key,flight))reserved-=flight.reservation();rejections++;flight.ready().completeExceptionally(failure);}
                throw failure;
            }
        }
    }
    private synchronized List<Integer> candidates(Entry e,Map<String,QueryValue> bindings,QueryBudget budget) {
        check();List<Integer> best=null;
        // Prefer any existing selective posting before constructing another index.
        for(var binding:bindings.entrySet()) {
            var index=e.indexes.get(binding.getKey());
            if(index!=null){var found=index.getOrDefault(binding.getValue(),List.of());if(best==null||found.size()<best.size())best=found;}
        }
        if(best==null && !bindings.isEmpty()) {
            String column=bindings.keySet().stream().sorted().findFirst().orElseThrow();
            long charge=256L+2L*column.length()+128L*e.rows.size();
            if(e.indexes.size()<policy.maxIndexesPerEntry() && charge<=policy.maxIndexBytes()
                    && charge<=policy.maxEntryBytes()-e.bytes && charge<=budget.memoryBytes() && room(charge)) {
                var built=new HashMap<QueryValue,List<Integer>>();
                for(int i=0;i<e.rows.size();i++){budget.check();var value=e.rows.get(i).values().get(column);if(value!=null)built.computeIfAbsent(value,ignored->new ArrayList<>()).add(i);}
                // Privately immutable after publication; no second copy doubles the build peak.
                e.indexes.put(column,built);e.bytes+=charge;retained+=charge;indexBuilds++;peak();
                best=built.getOrDefault(bindings.get(column),List.of());
            } else indexFallbacks++;
        }
        if(best!=null)indexLookups++;return best;
    }
    public final class Handle implements AutoCloseable {
        private Entry entry; private Runnable validate;
        private final Set<RowCursor> cursors=new HashSet<>();
        private Handle(Entry entry,Runnable validate){this.entry=entry;this.validate=validate;}
        private void current(){if(entry==null)throw new IllegalStateException("Materialized result closed");synchronized(ResultCache.this){check();}validate.run();}
        public long rowCount(){current();return entry.rows.size();}
        public Set<String> variables(){current();return entry.variables;}
        public Set<String> indexedVariables(){current();synchronized(ResultCache.this){return Set.copyOf(entry.indexes.keySet());}}
        public ScanSource.Statistics statistics(){current();var ndv=new HashMap<String,Double>();synchronized(ResultCache.this){entry.indexes.forEach((key,index)->ndv.put(key,(double)index.size()));}return new ScanSource.Statistics(entry.rows.size(),ndv);}
        public CloseableIterator<QueryRow> open(Map<String,QueryValue> bindings,QueryBudget budget,QueryMetrics metrics) {
            budget.check();current();var bound=Map.copyOf(bindings);
            if(!entry.variables.containsAll(bound.keySet()))throw new IllegalArgumentException("Unknown materialized result variable");
            var postings=candidates(entry,bound,budget);budget.check();validate.run();
            synchronized(ResultCache.this){check();pin(entry);}
            var cursor=new RowCursor(this,entry,postings,bound,validate,budget,metrics);cursors.add(cursor);return cursor;
        }
        public void close(){if(entry!=null){for(var c:List.copyOf(cursors))c.close();release(entry);entry=null;validate=null;}}
    }
    private final class RowCursor extends SourceCursor<QueryRow> {
        private Handle owner;private Entry entry;private List<Integer> postings;private Map<String,QueryValue> bound;private Runnable validate;
        private final QueryMetrics metrics;private final QueryBudget budget;private int offset;
        RowCursor(Handle owner,Entry entry,List<Integer> postings,Map<String,QueryValue> bound,Runnable validate,QueryBudget budget,QueryMetrics metrics){
            super(budget,metrics);this.owner=owner;this.entry=entry;this.postings=postings;this.bound=bound;this.validate=validate;this.metrics=metrics;this.budget=budget;
        }
        protected QueryRow fetch(){
            synchronized(ResultCache.this){check();}validate.run();
            int size=postings==null?entry.rows.size():postings.size();
            while(offset<size){budget.check();var row=entry.rows.get(postings==null?offset++:postings.get(offset++));metrics.increment(EXAMINED);synchronized(ResultCache.this){examined++;}
                if(bound.entrySet().stream().allMatch(e->e.getValue().equals(row.values().get(e.getKey()))))return row;}
            return null;
        }
        protected void release(){owner.cursors.remove(this);ResultCache.this.release(entry);entry=null;owner=null;postings=null;bound=Map.of();validate=null;}
    }
    public synchronized MaterializedQueryCache.Stats stats(){return new MaterializedQueryCache.Stats(entries.size(),retained,reserved,peak,flights.size(),waiting,pins,hits,builds,evictions,rejections,indexBuilds,indexFallbacks,indexLookups,examined);}
    public synchronized void clear(){epoch++;for(var e:entries.values())retire(e);entries.clear();}
    public synchronized void close(){if(!closed){closed=true;clear();}}
}
