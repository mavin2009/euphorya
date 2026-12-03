package io.euphorya.algebra;

import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

class ParsedQueryTest {
    @Test void semanticProfilesCannotBeRelabeledEvenUnderSharedOperators() {
        var rdf = new LogicalPlan.Match(new GraphScope.Default(), new Slot.Variable("s"), new Slot.Variable("p"), new Slot.Variable("o"));
        var pg = new LogicalPlan.PropertyMatch(new PropertyPattern(List.of(new PropertyPattern.Node("n", Set.of())),
                List.of(), PropertyPattern.Uniqueness.RELATIONSHIP_PER_MATCH));
        assertThrows(IllegalArgumentException.class,
                () -> new ParsedQuery(QueryLanguage.OPENCYPHER_9, "g", new LogicalPlan.Distinct(rdf)));
        assertThrows(IllegalArgumentException.class,
                () -> new ParsedQuery(QueryLanguage.SPARQL_11, "g", new LogicalPlan.Join(new LogicalPlan.Unit(), pg)));
    }
}
