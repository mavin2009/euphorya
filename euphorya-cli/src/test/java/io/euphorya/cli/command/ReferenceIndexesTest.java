package io.euphorya.cli.command;

import io.euphorya.model.*;
import io.euphorya.rdf.store.NativeRdfStore;
import io.euphorya.source.*;
import io.euphorya.text.lucene.LuceneRdfIndex;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ReferenceIndexesTest {
    private static QueryBudget budget(){return new QueryBudget(8L<<20,0,Instant.now().plusSeconds(30),()->false);}
    @Test void requestsShareCurrentPostingsAndActiveReadersPinTheirGeneration(){
        var predicate=new Term.Iri("urn:label");var subject=new Term.Iri("urn:entity");
        var label=new Term.Literal("Name",new Term.Iri("http://www.w3.org/2001/XMLSchema#string"),Optional.empty());
        var match=new TextMatch(Optional.empty(),predicate,"NAME","",true);
        try(var store=new NativeRdfStore(null,100,budget());var indexes=new ReferenceIndexes(store,Set.of(predicate),LuceneRdfIndex.Limits.defaults())){
            var old=indexes.acquire(false,budget());var pinned=old.dataset();
            try(var again=indexes.acquire(false,budget())){assertSame(pinned,again.dataset());}
            store.apply(List.of(RdfChange.add(List.of(Quad.triple(subject,predicate,label)))),budget());
            try(var updated=indexes.acquire(false,budget())){
                assertNotSame(pinned,updated.dataset());
                try(var rows=pinned.textSource(match).open(Map.of(),budget(),new QueryMetrics())){assertFalse(rows.hasNext());}
                try(var rows=updated.dataset().textSource(match).open(Map.of(),budget(),new QueryMetrics())){assertEquals(subject,rows.next().values().get("entity"));assertFalse(rows.hasNext());}
                indexes.close(); // Existing lease continues to own the retired reader.
                try(var rows=updated.dataset().textSource(match).open(Map.of(),budget(),new QueryMetrics())){assertTrue(rows.hasNext());}
            }
            old.close();assertThrows(IllegalStateException.class,()->pinned.textSource(match));
        }
    }
}
