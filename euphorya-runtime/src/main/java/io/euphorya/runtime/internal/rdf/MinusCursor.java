package io.euphorya.runtime.internal.rdf;

import io.euphorya.model.*;
import io.euphorya.source.*;
import io.euphorya.runtime.internal.support.*;
import java.util.function.Supplier;

/** SPARQL MINUS: compatible mappings eliminate a row only when their bound domains intersect. */
final class MinusCursor extends PullCursor {
    private final Supplier<CloseableIterator<QueryRow>> left,right;
    private final QueryBudget budget;
    private final QueryMetrics metrics;
    private final MemoryAccount memory;
    private CloseableIterator<QueryRow> outer,inner;
    private QueryRow row;
    private long bytes;
    MinusCursor(Supplier<CloseableIterator<QueryRow>> left,Supplier<CloseableIterator<QueryRow>> right,
                QueryBudget budget,QueryMetrics metrics,MemoryAccount memory){
        super(budget);this.left=left;this.right=right;this.budget=budget;this.metrics=metrics;this.memory=memory;
    }
    protected QueryRow fetch(){
        if(outer==null)outer=left.get();
        while(true){
            budget.check();row=null;memory.release(bytes);bytes=0;
            if(!outer.hasNext())return null;
            row=outer.next();bytes=memory.retain(row);inner=right.get();boolean eliminated=false;
            while(inner.hasNext()){
                budget.check();var candidate=inner.next();metrics.increment(QueryMetrics.Counter.JOIN_CANDIDATES);
                if(matches(row,candidate)){eliminated=true;break;}
            }
            inner.close();inner=null;
            if(!eliminated)return row;
        }
    }
    private static boolean matches(QueryRow left,QueryRow right){
        boolean shared=false;
        for(var entry:left.values().entrySet())if(right.values().containsKey(entry.getKey())){
            shared=true;if(!entry.getValue().equals(right.values().get(entry.getKey())))return false;
        }
        return shared;
    }
    protected void release(){
        try{if(inner!=null)inner.close();}
        finally{try{if(outer!=null)outer.close();}finally{inner=null;outer=null;row=null;memory.release(bytes);bytes=0;}}
    }
}
