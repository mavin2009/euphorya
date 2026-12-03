package io.euphorya.cypher.internal.lowering;
import io.euphorya.cypher.*;

import io.euphorya.algebra.*;
import io.euphorya.cypher.parser.CypherParser.*;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.tree.ParseTree;
import java.util.*;

/** Whitelist lowering. Never use a generic visitor that silently skips unknown children. */
public final class CypherLowering {
    private final Map<String, String> variableKinds = new LinkedHashMap<>();
    private final Set<String> reservedNames = new HashSet<>();
    private int anonymous;

    public LogicalPlan lower(OC_CypherContext cypher) {
        reserveNames(cypher);
        var query = cypher.oC_Statement().oC_Query().oC_RegularQuery();
        if (query == null || !query.oC_Union().isEmpty()) throw unsupported("CALL/UNION");
        var single = query.oC_SingleQuery().oC_SinglePartQuery();
        if (single == null || !single.oC_UpdatingClause().isEmpty() || single.oC_Return() == null)
            throw unsupported("WITH or updates");
        if (single.oC_ReadingClause().size() != 1 || single.oC_ReadingClause(0).oC_Match() == null)
            throw unsupported("Exactly one MATCH is supported");
        var match = single.oC_ReadingClause(0).oC_Match();
        if (match.OPTIONAL() != null || match.oC_Where() != null) throw unsupported("OPTIONAL MATCH/WHERE");
        var nodes = new ArrayList<PropertyPattern.Node>();
        var relationships = new ArrayList<PropertyPattern.Relationship>();
        for (var part : match.oC_Pattern().oC_PatternPart()) {
            if (part.oC_Variable() != null) throw unsupported("Named paths");
            var element = part.oC_AnonymousPatternPart().oC_PatternElement();
            if (element.oC_NodePattern() == null) throw unsupported("Parenthesized patterns");
            var left = node(element.oC_NodePattern()); nodes.add(left);
            for (var chain : element.oC_PatternElementChain()) {
                var right = node(chain.oC_NodePattern()); nodes.add(right);
                relationships.add(relationship(chain.oC_RelationshipPattern(), left.variable(), right.variable()));
                left = right;
            }
        }
        LogicalPlan result = new LogicalPlan.PropertyMatch(new PropertyPattern(nodes, relationships,
                PropertyPattern.Uniqueness.RELATIONSHIP_PER_MATCH));
        var projection = single.oC_Return().oC_ProjectionBody();
        if (projection.oC_Order() != null) throw unsupported("ORDER BY");
        var items = projection.oC_ProjectionItems();
        if (items.getChild(0).getText().equals("*")) throw unsupported("RETURN *");
        var columns = new ArrayList<LogicalPlan.GraphProjection>();
        var names = new HashSet<String>();
        for (var item : items.oC_ProjectionItem()) {
            var expression = expression(item.oC_Expression());
            String name = item.oC_Variable() == null ? item.oC_Expression().getText() : name(item.oC_Variable().getText());
            if (!names.add(name)) throw new IllegalArgumentException("Duplicate output column: " + name);
            columns.add(new LogicalPlan.GraphProjection(name, expression));
        }
        result = new LogicalPlan.GraphProject(result, columns);
        if (projection.DISTINCT() != null) result = new LogicalPlan.Distinct(result);
        if (projection.oC_Skip() != null || projection.oC_Limit() != null) {
            long skip = projection.oC_Skip() == null ? 0 : count(projection.oC_Skip().oC_Expression());
            long limit = projection.oC_Limit() == null ? Long.MAX_VALUE : count(projection.oC_Limit().oC_Expression());
            result = new LogicalPlan.Slice(result, skip, limit);
        }
        return result;
    }

    private PropertyPattern.Node node(OC_NodePatternContext node) {
        if (node.oC_Properties() != null) throw unsupported("Inline property maps");
        String variable;
        if(node.oC_Variable()==null) {
            do { variable="__euphorya_anonymous_"+anonymous++; } while(!reservedNames.add(variable));
            // Internal bindings participate in matching but cannot be referenced in RETURN.
        } else { variable=name(node.oC_Variable().getText()); register(variable,"node"); }
        var labels = new LinkedHashSet<String>();
        if (node.oC_NodeLabels() != null)
            for (var label : node.oC_NodeLabels().oC_NodeLabel()) labels.add(name(label.oC_LabelName().getText()));
        return new PropertyPattern.Node(variable, labels);
    }

    private void reserveNames(ParseTree tree) {
        if(tree instanceof OC_VariableContext variable)reservedNames.add(name(variable.getText()));
        for(int i=0;i<tree.getChildCount();i++)reserveNames(tree.getChild(i));
    }

    private PropertyPattern.Relationship relationship(OC_RelationshipPatternContext pattern, String left, String right) {
        if (pattern.oC_LeftArrowHead() != null && pattern.oC_RightArrowHead() != null)
            throw unsupported("Double-headed relationship patterns");
        var direction = pattern.oC_LeftArrowHead() != null ? PropertyPattern.Direction.INCOMING
                : pattern.oC_RightArrowHead() != null ? PropertyPattern.Direction.OUTGOING : PropertyPattern.Direction.UNDIRECTED;
        Optional<String> variable = Optional.empty();
        var types = new LinkedHashSet<String>();
        var detail = pattern.oC_RelationshipDetail();
        if (detail != null) {
            if (detail.oC_RangeLiteral() != null || detail.oC_Properties() != null)
                throw unsupported("Variable-length relationships/inline properties");
            if (detail.oC_Variable() != null) {
                variable = Optional.of(name(detail.oC_Variable().getText())); register(variable.get(), "relationship");
            }
            if (detail.oC_RelationshipTypes() != null)
                for (var type : detail.oC_RelationshipTypes().oC_RelTypeName()) types.add(name(type.getText()));
        }
        return new PropertyPattern.Relationship(variable, left, right, types, direction);
    }

    private GraphExpression expression(ParseTree tree) {
        if (tree instanceof OC_VariableContext variable) {
            String name = name(variable.getText());
            if (!variableKinds.containsKey(name)) throw new IllegalArgumentException("Unknown variable: " + name);
            return new GraphExpression.Variable(name);
        }
        if (tree instanceof OC_NonArithmeticOperatorExpressionContext expr) {
            if (!expr.oC_ListOperatorExpression().isEmpty() || expr.oC_NodeLabels() != null)
                throw unsupported("List/label expressions");
            GraphExpression result = expression(expr.oC_Atom());
            for (var property : expr.oC_PropertyLookup())
                result = new GraphExpression.Property(result, name(property.oC_PropertyKeyName().getText()));
            return result;
        }
        // Only transparent single-child precedence rules: operators are never discarded.
        if (tree instanceof ParserRuleContext && tree.getChildCount() == 1) return expression(tree.getChild(0));
        throw unsupported("Only variables and property access are supported in RETURN");
    }

    private void register(String name, String kind) {
        String previous = variableKinds.putIfAbsent(name, kind);
        if (previous != null && !previous.equals(kind)) throw new IllegalArgumentException("Variable used as node and relationship: " + name);
    }
    private long count(OC_ExpressionContext expression) {
        String value = expression.getText();
        if (!value.matches("[0-9]+")) throw unsupported("SKIP/LIMIT requires a nonnegative decimal integer literal");
        try { return Long.parseLong(value); }
        catch (NumberFormatException e) { throw new IllegalArgumentException("SKIP/LIMIT exceeds signed 64-bit range", e); }
    }
    private static String name(String text) {
        if (text.indexOf('\\') >= 0) throw unsupported("Escaped Unicode identifiers");
        return text.startsWith("`") ? text.substring(1, text.length() - 1).replace("``", "`") : text;
    }
    private static UnsupportedOperationException unsupported(String feature) {
        return new UnsupportedOperationException("Cypher lowering not implemented: " + feature + "; see README.md#supported-scope");
    }
}
