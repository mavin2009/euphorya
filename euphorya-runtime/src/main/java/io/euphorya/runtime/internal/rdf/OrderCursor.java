package io.euphorya.runtime.internal.rdf;

import io.euphorya.algebra.SolutionModifier;
import io.euphorya.model.*;
import io.euphorya.source.*;
import io.euphorya.runtime.internal.expression.ScalarExpressions;
import io.euphorya.runtime.internal.support.*;
import java.util.*;
import java.util.function.Supplier;

/** Stable ORDER BY; a top-k heap retains at most OFFSET+LIMIT rows when the planner proves it safe. */
final class OrderCursor extends PullCursor {
    private record Entry(QueryRow row,List<ScalarExpressions.OrderKey> keys,long ordinal,long charge){}
    private final Supplier<CloseableIterator<QueryRow>> factory;
    private final SolutionModifier.Order order;
    private final QueryBudget budget;
    private final QueryMetrics metrics;
    private final MemoryAccount memory;
    private final Comparator<Entry> comparator;
    private PriorityQueue<Entry> heap;
    private CloseableIterator<QueryRow> input;
    private List<Entry> sorted;
    private int position;
    private long bytes,ordinal;
    OrderCursor(Supplier<CloseableIterator<QueryRow>> factory,SolutionModifier.Order order,QueryBudget budget,QueryMetrics metrics,MemoryAccount memory){
        super(budget);this.factory=factory;this.order=order;this.budget=budget;this.metrics=metrics;this.memory=memory;
        comparator=(a,b)->{
            budget.check();
            for(int i=0;i<order.keys().size();i++){
                int comparison=a.keys().get(i).compareTo(b.keys().get(i));
                if(comparison!=0)return order.keys().get(i).ascending()?Integer.signum(comparison):-Integer.signum(comparison);
            }
            return Long.compare(a.ordinal(),b.ordinal());
        };
        heap=new PriorityQueue<>(11,comparator.reversed());
    }
    protected QueryRow fetch(){
        if(order.maxRows()==0)return null;
        if(sorted==null){
            input=factory.get();
            while(input.hasNext()){
                budget.check();var row=input.next();metrics.increment(QueryMetrics.Counter.SORT_INPUT_ROWS);
                var keys=new ArrayList<ScalarExpressions.OrderKey>(order.keys().size());
                for(int i=0;i<order.keys().size();i++){
                    var value=ScalarExpressions.optional(order.keys().get(i).expression(),row).orElse(null);
                    keys.add(ScalarExpressions.orderKey(value));
                }
                var candidate=new Entry(row,keys,ordinal++,0);
                if(heap.size()>=order.maxRows()&&comparator.compare(candidate,heap.peek())>=0)continue;
                if(heap.size()>=order.maxRows()){var removed=heap.remove();memory.release(removed.charge());bytes-=removed.charge();}
                // Rejected candidates never allocate retained-row accounting maps.
                long keyBytes=128;var chargeValues=new HashMap<String,QueryValue>(row.values());
                for(int i=0;i<keys.size();i++){
                    var key=keys.get(i);keyBytes+=key.retainedBytes();
                    if(key.term()!=null)chargeValues.put("\u0000sort"+i,key.term());
                }
                long charge=memory.retain(new QueryRow(chargeValues),keyBytes);bytes+=charge;
                heap.add(new Entry(row,keys,candidate.ordinal(),charge));metrics.increment(QueryMetrics.Counter.SORT_RETAINED_ROWS);
            }
            input.close();input=null;
            sorted=new ArrayList<>(heap);heap.clear();heap=null;sorted.sort(comparator);
        }
        if(position==sorted.size())return null;
        var result=sorted.set(position++,null);memory.release(result.charge());bytes-=result.charge();return result.row();
    }
    protected void release(){
        try{if(input!=null)input.close();}
        finally{input=null;if(heap!=null){heap.clear();heap=null;}if(sorted!=null){sorted.clear();sorted=null;}memory.release(bytes);bytes=0;}
    }
}
