package io.euphorya.cypher;

import io.euphorya.algebra.*;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

class CypherFrontendTest {
    @Test void graphResultLoweringKeepsEntitiesAndRejectsScalarColumns() {
        var graph = frontend.parseGraph(QueryRequest.cypher("MATCH (a)-[r]->(b) RETURN DISTINCT r AS edge, a LIMIT 2", "g"));
        assertInstanceOf(LogicalPlan.Slice.class, graph.input().plan());
        assertThrows(IllegalArgumentException.class, () -> frontend.parseGraph(QueryRequest.cypher("MATCH (n) RETURN n.name", "g")));
        assertThrows(UnsupportedOperationException.class, () -> frontend.parseGraph(QueryRequest.cypher("CREATE (n) RETURN n", "g")));
    }
    @Test void anonymousNodesCannotCaptureOrExposeUserVariables() {
        var project=(LogicalPlan.GraphProject)parse("MATCH (__euphorya_anonymous_0)-[r]->() RETURN __euphorya_anonymous_0, r");
        var pattern=((LogicalPlan.PropertyMatch)project.input()).pattern();
        assertNotEquals(pattern.nodes().get(0).variable(),pattern.nodes().get(1).variable());
        assertThrows(IllegalArgumentException.class,()->parse("MATCH ()-[r]->() RETURN __euphorya_anonymous_0"));
        var quoted=(LogicalPlan.GraphProject)parse("MATCH (`__euphorya_anonymous_0`)-[r]->() RETURN r");
        assertEquals(2,((LogicalPlan.PropertyMatch)quoted.input()).pattern().nodes().stream().map(PropertyPattern.Node::variable).distinct().count());
    }
    private final CypherFrontend frontend = new CypherFrontend();
    private LogicalPlan parse(String query) { return frontend.parse(QueryRequest.cypher(query, "people")).plan(); }
    @Test void preservesLabelsRelationshipIdentityDirectionAndProjection() {
        var plan = assertInstanceOf(LogicalPlan.Slice.class,
                parse("MATCH (a:Person)-[r:KNOWS]->(b:Person) RETURN DISTINCT a.name AS name, r, b SKIP 1 LIMIT 5"));
        assertEquals(1, plan.offset()); assertEquals(5, plan.limit());
        var distinct = assertInstanceOf(LogicalPlan.Distinct.class, plan.input());
        var project = assertInstanceOf(LogicalPlan.GraphProject.class, distinct.input());
        assertEquals(List.of("name", "r", "b"), project.items().stream().map(LogicalPlan.GraphProjection::name).toList());
        assertEquals(new GraphExpression.Property(new GraphExpression.Variable("a"), "name"), project.items().getFirst().expression());
        var pattern = assertInstanceOf(LogicalPlan.PropertyMatch.class, project.input()).pattern();
        assertEquals(Set.of("Person"), pattern.nodes().getFirst().labels());
        assertEquals("r", pattern.relationships().getFirst().variable().orElseThrow());
        assertEquals(PropertyPattern.Direction.OUTGOING, pattern.relationships().getFirst().direction());
        assertEquals(PropertyPattern.Uniqueness.RELATIONSHIP_PER_MATCH, pattern.uniqueness());
    }
    @Test void retainsAnonymousRelationshipOccurrencesAcrossCommaPatterns() {
        var project = (LogicalPlan.GraphProject) parse("MATCH (a)<-[:A|B]-(b), (a)--(b), (a)--(b) RETURN a");
        var pattern = ((LogicalPlan.PropertyMatch)project.input()).pattern();
        assertEquals(3, pattern.relationships().size());
        assertEquals(PropertyPattern.Direction.INCOMING, pattern.relationships().getFirst().direction());
        assertEquals(Set.of("A", "B"), pattern.relationships().getFirst().types());
        assertEquals(PropertyPattern.Direction.UNDIRECTED, pattern.relationships().get(1).direction());
    }
    @Test void lexerHandlesCaseCommentsAndEscapedNames() {
        var project = (LogicalPlan.GraphProject) parse("match (`a``b`:`Person Label`) // comment\n return `a``b`.`display name` AS label;");
        var property = (GraphExpression.Property) project.items().getFirst().expression();
        assertEquals("display name", property.key());
        assertEquals("a`b", ((GraphExpression.Variable) property.owner()).name());
    }
    @Test void unsupportedFeaturesCannotDisappearDuringLowering() {
        for (String query : List.of(
                "MATCH (n) WHERE n.age > 1 RETURN n", "OPTIONAL MATCH (n) RETURN n",
                "MATCH (n) RETURN n ORDER BY n", "MATCH (n) RETURN n + 1", "MATCH (n) RETURN NOT n",
                "MATCH (n) RETURN n IS NULL", "MATCH (n) RETURN count(n)", "MATCH (n) RETURN n[0]",
                "MATCH (n) RETURN n:Label", "MATCH (n) RETURN $value", "MATCH (n) RETURN *",
                "MATCH (n {name:'A'}) RETURN n", "MATCH () RETURN 1", "MATCH (a)-[*1..3]->(b) RETURN a",
                "MATCH p=(a)-->(b) RETURN p", "MATCH (a) MATCH (b) RETURN a",
                "MATCH (n) WITH n RETURN n", "CREATE (n) RETURN n", "MATCH (n) SET n.x=1 RETURN n",
                "MATCH (n) RETURN n UNION MATCH (m) RETURN m", "CALL db.labels()",
                "MATCH (n) RETURN n SKIP -1", "MATCH (n) RETURN n LIMIT 1+1"))
            assertThrows(UnsupportedOperationException.class, () -> parse(query), query);
    }
    @Test void syntaxAndScopeErrorsFailBeforePlanning() {
        for (String query : List.of("MATCH (n RETURN n", "MATCH (n) RETURN n @", "MATCH (n) RETURN n garbage",
                "MATCH (n) RETURN n; MATCH (m) RETURN m", "MATCH (n) RETURN unknown",
                "MATCH (n)-[n]->(m) RETURN n", "MATCH (n) RETURN n AS x, n AS x"))
            assertThrows(IllegalArgumentException.class, () -> parse(query), query);
    }
}
