package io.euphorya.source;

import io.euphorya.model.*;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.*;
import static org.junit.jupiter.api.Assertions.*;

class ScanProjectionTest {
    private static QueryBudget budget(AtomicBoolean cancelled) { return new QueryBudget(1024,0,Instant.now().plusSeconds(30),cancelled::get); }
    private static ScanSource source(AtomicInteger opens,AtomicInteger closes,boolean fail) {
        return new ScanSource() {
            public Set<String> variables() { return Set.of("s","hidden"); }
            public Set<String> lookupVariables() { return variables(); }
            public Statistics statistics() { return new Statistics(2,Map.of("s",1d,"hidden",2d)); }
            public CloseableIterator<QueryRow> open(Map<String,QueryValue> bindings,QueryBudget budget,QueryMetrics metrics) {
                opens.incrementAndGet();
                return new CloseableIterator<>() {
                    int index; boolean closed;
                    public boolean hasNext() { if(fail) throw new IllegalStateException("read failed"); return index<2; }
                    public QueryRow next() { return new QueryRow(Map.of("s",new Term.Iri("urn:s"),"hidden",new Term.Iri("urn:h"+index++))); }
                    public void close() { if(!closed) {closed=true; closes.incrementAndGet();} }
                };
            }
        };
    }
    @Test void fallbackProjectsMetadataAndRowsWithoutCollapsingDuplicates() {
        var opens=new AtomicInteger(); var closes=new AtomicInteger(); var source=source(opens,closes,false);
        var required=new HashSet<>(Set.of("s")); var projected=source.project(required); required.clear();
        assertSame(source,source.project(source.variables()));
        assertEquals(Set.of("s"),projected.variables()); assertEquals(Set.of("s"),projected.lookupVariables());
        assertEquals(Map.of("s",1d),projected.statistics().distinct()); assertEquals(2,projected.statistics().estimatedRows());
        var result=new ArrayList<QueryRow>();
        try(var cursor=projected.open(Map.of(),budget(new AtomicBoolean()),new QueryMetrics())) {cursor.forEachRemaining(result::add);}
        assertEquals(2,result.size()); assertEquals(result.get(0),result.get(1)); assertEquals(Set.of("s"),result.getFirst().values().keySet());
        assertEquals(1,closes.get());
        try(var cursor=projected.project(Set.of()).open(Map.of(),budget(new AtomicBoolean()),new QueryMetrics())) {
            assertEquals(new QueryRow(Map.of()),cursor.next()); assertEquals(new QueryRow(Map.of()),cursor.next()); assertFalse(cursor.hasNext());
        }
        assertEquals(2,closes.get());
    }
    @Test void rejectsUnknownOutputsAndHiddenBindingsBeforeOpeningSource() {
        var opens=new AtomicInteger(); var projected=source(opens,new AtomicInteger(),false).project(Set.of("s"));
        assertThrows(IllegalArgumentException.class,()->projected.project(Set.of("hidden")));
        assertThrows(IllegalArgumentException.class,()->projected.open(Map.of("hidden",new Term.Iri("urn:x")),budget(new AtomicBoolean()),new QueryMetrics()));
        assertEquals(0,opens.get());
    }
    @Test void fallbackClosesOnCancellationAndReadFailure() {
        for(boolean fail:new boolean[]{false,true}) {
            var closes=new AtomicInteger(); var cancelled=new AtomicBoolean();
            try(var cursor=source(new AtomicInteger(),closes,fail).project(Set.of("s")).open(Map.of(),budget(cancelled),new QueryMetrics())) {
                if(!fail) {cursor.next(); cancelled.set(true);}
                assertThrows(IllegalStateException.class,cursor::hasNext);
                assertEquals(1,closes.get()); assertFalse(cursor.hasNext());
            }
        }
    }
}
