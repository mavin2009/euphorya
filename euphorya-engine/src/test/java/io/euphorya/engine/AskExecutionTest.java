package io.euphorya.engine;

import io.euphorya.algebra.QueryRequest;
import io.euphorya.model.*;
import io.euphorya.rdf.memory.MemoryRdfDataset;
import io.euphorya.source.QueryBudget;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class AskExecutionTest {
    static QueryBudget budget(){return new QueryBudget(1L<<20,0,Instant.now().plusSeconds(30),()->false);}
    static QueryRequest ask(String s){return QueryRequest.sparql(s,"urn:base:");}
    @Test void booleanResultsDistinguishEmptyGraphFromEmptyPattern(){
        var engine=new EuphoryaEngine(new MemoryRdfDataset("default",List.of()));
        assertFalse(engine.ask(ask("ASK {?s ?p ?o}"),budget()));
        assertTrue(engine.ask(ask("ASK {}"),budget()));
        assertTrue(engine.ask(ask("ASK {OPTIONAL {?s ?p ?o}}"),budget()));
    }
    @Test void prefixesCommentsAndNamedGraphsUseNormalQuerySemantics(){
        var q=new Quad(Optional.of(new Term.Iri("urn:g")),new Term.Iri("urn:s"),new Term.Iri("urn:p"),new Term.Iri("urn:o"));
        var engine=new EuphoryaEngine(new MemoryRdfDataset("default",List.of(q)));
        assertTrue(engine.ask(ask("# query\nPREFIX x:<urn:> ASK {GRAPH x:g {x:s x:p x:o}}"),budget()));
        assertFalse(engine.ask(ask("ASK {?s ?p ?o}"),budget()));
    }
    @Test void booleanQueriesEvaluateFiltersAndAssignments(){
        var engine=new EuphoryaEngine(new MemoryRdfDataset("default",List.of()));
        assertTrue(engine.ask(ask("ASK {VALUES ?n {1 2 3} BIND(?n * 2 AS ?v) FILTER(?v > 4)}"),budget()));
        assertFalse(engine.ask(ask("ASK {VALUES ?n {1 2 3} FILTER(?missing > 4)}"),budget()));
    }
    @Test void preparationRejectsNonBooleanFormsAndUnsupportedAlgebra(){
        var engine=new EuphoryaEngine(new MemoryRdfDataset("default",List.of()));
        assertThrows(IllegalArgumentException.class,()->engine.prepareAsk(ask("SELECT * WHERE {}"),budget()));
        assertThrows(UnsupportedOperationException.class,()->engine.prepareAsk(ask("ASK {SERVICE <urn:endpoint> {?s ?p ?o}}"),budget()));
    }
    @Test void firstMatchClosesAllScansAndReleasesRetainedState(){
        var engine=new EuphoryaEngine(new MemoryRdfDataset("default",List.of(Quad.triple(new Term.Iri("urn:s"),new Term.Iri("urn:p"),new Term.Iri("urn:o")))));
        var prepared=engine.prepareAsk(ask("ASK {?s ?p ?o}"),budget());
        try(var rows=prepared.solutions().execute(budget())){
            assertTrue(rows.hasNext());rows.next();assertFalse(rows.hasNext());
            assertEquals(0,rows.metrics().retainedBytes());
            assertEquals(rows.metrics().count(io.euphorya.source.QueryMetrics.Counter.CURSORS_OPENED),
                    rows.metrics().count(io.euphorya.source.QueryMetrics.Counter.CURSORS_CLOSED));
        }
        assertTrue(prepared.execute(budget()));
    }
}
