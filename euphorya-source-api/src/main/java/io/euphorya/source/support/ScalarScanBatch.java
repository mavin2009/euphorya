package io.euphorya.source.support;

import io.euphorya.model.*;
import io.euphorya.source.*;
import java.util.*;

/** Exact, lazy scalar fallback for correlated scan requests. */
public final class ScalarScanBatch {
    private ScalarScanBatch() {}
    public static CloseableIterator<ScanSource.ProbeRow> open(ScanSource source,List<Map<String,QueryValue>> probes,QueryBudget budget,QueryMetrics metrics) {
        var request=new ScanBatchRequest(probes,source.variables(),budget,metrics);
        return new SourceCursor<ScanSource.ProbeRow>(budget,metrics){
            int index;CloseableIterator<QueryRow> input;
            protected ScanSource.ProbeRow fetch(){
                while(index<request.probes().size()){budget.check();var bound=request.probes().get(index);
                    if(input==null)input=source.open(bound,budget,metrics);
                    while(input.hasNext()){budget.check();var row=input.next();
                        if(bound.entrySet().stream().allMatch(e->e.getValue().equals(row.values().get(e.getKey()))))return new ScanSource.ProbeRow(index,row);
                    }
                    input.close();input=null;index++;
                }
                return null;
            }
            protected void release(){try{if(input!=null)input.close();}finally{input=null;request.close();}}
        };
    }
}
