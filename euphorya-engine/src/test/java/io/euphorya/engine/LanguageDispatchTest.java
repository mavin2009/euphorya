package io.euphorya.engine;

import io.euphorya.algebra.*;
import io.euphorya.sparql.SparqlFrontend;
import io.euphorya.source.QueryBudget;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class LanguageDispatchTest {
    @Test void dispatchPreservesLanguageGraphScopeAndLegacySparqlApi() {
        var engine = new EuphoryaEngine();
        var cypher = engine.parse(QueryRequest.cypher("MATCH (p:Person) RETURN p", "people"));
        assertEquals(QueryLanguage.OPENCYPHER_9, cypher.language()); assertEquals("people", cypher.graph());
        assertInstanceOf(LogicalPlan.GraphProject.class, cypher.plan());
        var request = QueryRequest.sparql("SELECT ?s WHERE { ?s <urn:p> ?o }", "urn:base:");
        assertEquals(QueryLanguage.SPARQL_11, engine.parse(request).language());
        assertEquals(engine.parse(request).plan(), engine.parse(request.text(), "urn:base:"));
    }
    @Test void registrationIsExplicitAndRejectsDuplicates() {
        assertThrows(IllegalArgumentException.class, () -> new EuphoryaEngine(List.of(new SparqlFrontend(), new SparqlFrontend())));
        var sparqlOnly = new EuphoryaEngine(List.of(new SparqlFrontend()));
        assertThrows(UnsupportedOperationException.class,
                () -> sparqlOnly.parse(QueryRequest.cypher("MATCH (n) RETURN n", "g")));
        assertThrows(IllegalArgumentException.class,
                () -> new SparqlFrontend().parse(QueryRequest.cypher("MATCH (n) RETURN n", "g")));
    }
    @Test void unconfiguredEngineDoesNotPretendToExecute() {
        var engine = new EuphoryaEngine();
        var budget = new QueryBudget(1024, 0, Instant.now().plusSeconds(10), () -> false);
        for (var request : List.of(QueryRequest.cypher("MATCH (n) RETURN n", "g"),
                QueryRequest.sparql("SELECT ?s WHERE { ?s ?p ?o }", "urn:base:")))
            assertThrows(UnsupportedOperationException.class, () -> engine.query(request, budget));
    }
}
