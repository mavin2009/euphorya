package io.euphorya.runtime.internal.support;
import io.euphorya.runtime.*;

import io.euphorya.model.QueryRow;
import io.euphorya.model.Term;
import io.euphorya.model.GraphValue;
import io.euphorya.source.QueryMetrics;

/** Conservative accounting for retained hash/distinct/memo rows, not a JVM RSS measurement. */
public final class MemoryAccount {
    private final long limit;
    private final QueryMetrics metrics;
    public MemoryAccount(long limit, QueryMetrics metrics) { this.limit = limit; this.metrics = metrics; }
    public long retain(QueryRow row) {
        long bytes = estimate(row);
        if (bytes > limit - metrics.retainedBytes())
            throw new IllegalStateException("Query retained-memory budget exceeded; disk spill is not implemented");
        metrics.retainedBytes(metrics.retainedBytes() + bytes); return bytes;
    }
    /** Optional memo state may be bypassed without failing the query. */
    public long tryRetain(QueryRow row, long allowance) {
        long bytes = estimate(row);
        if (bytes > allowance || bytes > limit - metrics.retainedBytes()) return -1;
        metrics.retainedBytes(metrics.retainedBytes() + bytes); return bytes;
    }
    public static long estimate(QueryRow row) {
        long bytes = 128;
        for (var entry : row.values().entrySet()) {
            bytes = Math.addExact(bytes, 96L + 2L * entry.getKey().length());
            bytes = Math.addExact(bytes, switch (entry.getValue()) {
                case Term.Iri iri -> 48L + 2L * iri.value().length();
                case Term.BlankNode b -> 64L + 2L * (b.scope().length() + b.label().length());
                case Term.Literal l -> 96L + 2L * (l.lexical().length() + l.datatype().value().length() + l.language().orElse("").length());
                case GraphValue value -> graphBytes(value,0);
            });
        }
        return bytes;
    }
    private static long graphBytes(GraphValue value,int depth) {
        if(depth>64)throw new IllegalStateException("Graph value nesting exceeds 64");
        return switch(value) {
            case GraphValue.Text t -> 48L+2L*t.value().length();
            case GraphValue.Node n -> 80L+2L*(n.id().graph().length()+n.id().local().length());
            case GraphValue.Relationship r -> 80L+2L*(r.id().graph().length()+r.id().local().length());
            case GraphValue.Sequence list -> {long bytes=64;for(var v:list.values())bytes=Math.addExact(bytes,graphBytes(v,depth+1));yield bytes;}
            case GraphValue.Dictionary map -> {long bytes=128;for(var e:map.values().entrySet())bytes=Math.addExact(bytes,96L+2L*e.getKey().length()+graphBytes(e.getValue(),depth+1));yield bytes;}
            case GraphValue.Path path -> {long bytes=128;for(var n:path.nodes())bytes=Math.addExact(bytes,graphBytes(n,depth+1));for(var r:path.relationships())bytes=Math.addExact(bytes,graphBytes(r,depth+1));yield bytes;}
            default -> 32L;
        };
    }
    public void release(long bytes) { metrics.retainedBytes(metrics.retainedBytes() - bytes); }
}
