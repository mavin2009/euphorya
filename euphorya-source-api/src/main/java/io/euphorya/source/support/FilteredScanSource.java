package io.euphorya.source.support;

import io.euphorya.source.*;
import io.euphorya.model.*;
import java.util.*;
import java.util.function.Predicate;

/** Exact scan residuals plus proven RDF-term bindings. Keeps scalar and batch access capabilities. */
public final class FilteredScanSource implements ScanSource {
    private final ScanSource input;
    private final Map<String,QueryValue> fixed;
    private final Predicate<QueryRow> predicate;
    public FilteredScanSource(ScanSource input,Map<String,QueryValue> fixed,Predicate<QueryRow> predicate){
        this.input=Objects.requireNonNull(input);this.fixed=Map.copyOf(fixed);this.predicate=Objects.requireNonNull(predicate);
        if(!input.variables().containsAll(fixed.keySet()))throw new IllegalArgumentException("Unknown fixed binding");
    }
    public Set<String> variables(){return input.variables();}
    public Set<String> lookupVariables(){return input.lookupVariables();}
    public double scanCost(){return input.scanCost();}
    public double lookupCost(String variable){return input.lookupCost(variable);}
    public double lookupSetupCost(String variable){return input.lookupSetupCost(variable);}
    public int maxBatchSize(){return input.maxBatchSize();}
    public double batchLookupCost(String variable){return input.batchLookupCost(variable);}
    public Statistics statistics(){
        var stats=input.statistics();double reduction=1;
        for(var variable:fixed.keySet())reduction=Math.max(reduction,stats.distinct().getOrDefault(variable,1d));
        long rows=(long)Math.ceil(stats.estimatedRows()/reduction);var distinct=new HashMap<>(stats.distinct());
        distinct.replaceAll((k,n)->fixed.containsKey(k)?Math.min(rows,1d):Math.min(rows,n));
        return new Statistics(rows,distinct);
    }
    private Map<String,QueryValue> merge(Map<String,QueryValue> bindings){
        if(!variables().containsAll(bindings.keySet()))throw new IllegalArgumentException("Unknown binding");
        var result=new HashMap<>(fixed);
        for(var entry:bindings.entrySet()){
            var old=result.putIfAbsent(entry.getKey(),entry.getValue());
            if(old!=null&&!old.equals(entry.getValue()))return null;
        }
        return Map.copyOf(result);
    }
    private boolean accepts(QueryRow row,QueryMetrics metrics){
        metrics.increment(QueryMetrics.Counter.FILTER_TESTS);
        return fixed.entrySet().stream().allMatch(e->e.getValue().equals(row.values().get(e.getKey())))&&predicate.test(row);
    }
    public CloseableIterator<QueryRow> open(Map<String,QueryValue> bindings,QueryBudget budget,QueryMetrics metrics){
        budget.check();var bound=merge(bindings);
        return new SourceCursor<>(budget,metrics){
            CloseableIterator<QueryRow> rows;
            protected QueryRow fetch(){
                if(bound==null)return null;
                if(rows==null)rows=input.open(bound,budget,metrics);
                while(rows.hasNext()){budget.check();var row=rows.next();if(accepts(row,metrics))return row;}return null;
            }
            protected void release(){if(rows!=null)rows.close();rows=null;}
        };
    }
    public CloseableIterator<ProbeRow> openBatch(List<Map<String,QueryValue>> probes,QueryBudget budget,QueryMetrics metrics){
        budget.check();if(probes.size()>64)throw new IllegalArgumentException("At most 64 probes");
        var merged=new ArrayList<Map<String,QueryValue>>();
        for(var probe:probes){
            if(probe.isEmpty()||probe.size()>64)throw new IllegalArgumentException("Invalid probe");
            var bound=merge(probe);
            if(bound==null||bound.size()>64)return ScanSource.super.openBatch(probes,budget,metrics);
            merged.add(bound);
        }
        var rows=input.openBatch(merged,budget,metrics);
        return new SourceCursor<>(budget,metrics){
            protected ProbeRow fetch(){while(rows.hasNext()){budget.check();var row=rows.next();if(accepts(row.row(),metrics))return row;}return null;}
            protected void release(){rows.close();}
        };
    }
}
