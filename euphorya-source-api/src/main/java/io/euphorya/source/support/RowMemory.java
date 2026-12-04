package io.euphorya.source.support;

import io.euphorya.model.*;

/** Conservative retained-row estimate; excludes JVM RSS and source/driver allocations. */
public final class RowMemory {
    private RowMemory() {}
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
            case GraphValue.Decimal d -> 64L+2L*d.lexical().length();case GraphValue.Text t -> 48L+2L*t.value().length();
            case GraphValue.Node n -> 80L+2L*(n.id().graph().length()+n.id().local().length());
            case GraphValue.Relationship r -> 80L+2L*(r.id().graph().length()+r.id().local().length());
            case GraphValue.Sequence list -> {long bytes=64;for(var v:list.values())bytes=Math.addExact(bytes,graphBytes(v,depth+1));yield bytes;}
            case GraphValue.Dictionary map -> {long bytes=128;for(var e:map.values().entrySet())bytes=Math.addExact(bytes,96L+2L*e.getKey().length()+graphBytes(e.getValue(),depth+1));yield bytes;}
            case GraphValue.Path path -> {long bytes=128;for(var n:path.nodes())bytes=Math.addExact(bytes,graphBytes(n,depth+1));for(var r:path.relationships())bytes=Math.addExact(bytes,graphBytes(r,depth+1));yield bytes;}
            default -> 32L;
        };
    }
}
