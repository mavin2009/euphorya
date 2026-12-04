package io.euphorya.engine.internal.cache;

import io.euphorya.algebra.*;
import io.euphorya.engine.PreparedCypher;
import io.euphorya.engine.PreparedSelect;
import io.euphorya.engine.internal.compile.QueryTemplate;
import io.euphorya.model.Term;
import io.euphorya.planner.*;
import io.euphorya.runtime.ResultStage;
import io.euphorya.source.PlanningVersion;
import java.util.*;

/**
 * Deterministic metadata estimate, not heap instrumentation. Traverses only owned immutable structures.
 * Source objects, their buffers/indexes and opaque captured scan state are excluded; references are charged.
 * Unknown structures or traversal/admission limits bypass retention, never query execution.
 */
public final class PlanMetadataWeight {
    private static final int MAX_OBJECTS = 65_536;
    private final long limit;
    private final Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    private final ArrayDeque<Object> pending = new ArrayDeque<>();
    private long bytes = 128; // Entry, key envelope and accounting overhead.
    private boolean exceeded;

    private PlanMetadataWeight(long limit) { this.limit = limit; }
    public static long template(QueryRequest request, QueryTemplate template, long limit) {
        return new PlanMetadataWeight(limit).measure(request, template);
    }
    public static long sparql(QueryRequest request, PlanningVersion version, PreparedSelect plan, long limit) {
        var weight = new PlanMetadataWeight(limit);
        weight.charge(128L * plan.sources().size()); // Handle/map entries, not source-owned state.
        return weight.measure(request, version, plan.plan(), plan.planning(), plan.stages(), plan.snapshotVersion(), plan.sources().keySet());
    }
    public static long cypher(QueryRequest request, PlanningVersion version, PreparedCypher plan, long limit) {
        var weight = new PlanMetadataWeight(limit); weight.charge(128); // Source handle and prepared envelope.
        return weight.measure(request, version, plan.plan());
    }
    private void add(Object... values) {
        for (var value : values) {
            if (value == null || seen.contains(value)) continue;
            if (seen.size() >= MAX_OBJECTS) { exceeded = true; return; }
            seen.add(value); pending.push(value);
        }
    }
    private void charge(long amount) {
        if (amount < 0 || bytes > limit || amount > limit - bytes) exceeded = true;
        else bytes += amount;
    }
    private long measure(Object... roots) {
        add(roots);
        while (!exceeded && !pending.isEmpty()) {
            Object value = pending.pop();
            charge(64);
            switch (value) {
                case String text -> charge(2L * text.length());
                case Enum<?> ignored -> { }
                case Number ignored -> { }
                case Optional<?> optional -> optional.ifPresent(this::add);
                case Collection<?> collection -> {
                    charge(16L * collection.size());
                    if (!exceeded) for (var item : collection) { add(item); if (exceeded) break; }
                }
                case Map<?, ?> map -> {
                    charge(64L * map.size());
                    if (!exceeded) for (var entry : map.entrySet()) { add(entry.getKey(), entry.getValue()); if (exceeded) break; }
                }
                case QueryRequest request -> add(request.language(), request.text(), request.graph(), request.baseIri());
                case QueryTemplate template -> add(template.parsed(), template.rdfPatterns(), template.graphPatterns());
                case ParsedQuery query -> add(query.language(), query.graph(), query.plan());
                case PlanningVersion version -> add(version.snapshot(), version.dependencies());
                case ExecutionPlan plan -> add(plan.language(), plan.graph(), plan.root());
                case PlanningResult result -> add(result.plan(), result.reason());
                case Relation relation -> add(relation.id(), relation.variables(), relation.paths());
                case Relation.AccessPath path -> add(path.id(), path.distinct(), path.lookupKeys());
                case GraphPlan plan -> add(plan.graph(), plan.pattern(), plan.anchor(), plan.labels(), plan.projections());
                case PropertyPattern pattern -> add(pattern.nodes(), pattern.relationships(), pattern.uniqueness());
                case PropertyPattern.Node node -> add(node.variable(), node.labels());
                case PropertyPattern.Relationship rel -> add(rel.variable(), rel.left(), rel.right(), rel.types(), rel.direction());
                case LogicalPlan.GraphProjection projection -> add(projection.name(), projection.expression());
                case GraphExpression expression -> {
                    switch (expression) {
                        case GraphExpression.Variable variable -> add(variable.name());
                        case GraphExpression.Property property -> add(property.owner(), property.key());
                    }
                }
                case Slot slot -> {
                    switch (slot) {
                        case Slot.Variable variable -> add(variable.name());
                        case Slot.Constant constant -> add(constant.term());
                    }
                }
                case GraphScope scope -> {
                    switch (scope) {
                        case GraphScope.Default ignored -> { }
                        case GraphScope.Named named -> add(named.name());
                    }
                }
                case Term term -> {
                    switch (term) {
                        case Term.Iri iri -> add(iri.value());
                        case Term.BlankNode blank -> add(blank.scope(), blank.label());
                        case Term.Literal literal -> add(literal.lexical(), literal.datatype(), literal.language());
                    }
                }
                case ResultStage stage -> {
                    switch (stage) {
                        case ResultStage.Project projection -> add(projection.variables());
                        case ResultStage.Distinct ignored -> { }
                        case ResultStage.Slice ignored -> { }
                    }
                }
                case io.euphorya.algebra.RdfExpression expression -> {
                    switch(expression){
                        case io.euphorya.algebra.RdfExpression.Variable v -> add(v.name());
                        case io.euphorya.algebra.RdfExpression.Constant c -> add(c.value());
                        case io.euphorya.algebra.RdfExpression.Call c -> add(c.op(),c.arguments());
                    }
                }
                case io.euphorya.algebra.SolutionModifier.Key key -> add(key.expression());
                case io.euphorya.algebra.SolutionModifier modifier -> {
                    switch(modifier){
                        case io.euphorya.algebra.SolutionModifier.Project p -> add(p.variables());
                        case io.euphorya.algebra.SolutionModifier.Order o -> add(o.keys());
                        case io.euphorya.algebra.SolutionModifier.Distinct ignored -> {}
                        case io.euphorya.algebra.SolutionModifier.Slice ignored -> {}
                    }
                }
                case PhysicalPlan plan -> {
                    switch (plan) {
                        case PhysicalPlan.Modify m -> add(m.input(),m.modifier());
                        case PhysicalPlan.Filter f -> add(f.input(),f.condition());
                        case PhysicalPlan.Extend e -> add(e.input(),e.variable(),e.expression());
                        case PhysicalPlan.Minus m -> add(m.left(),m.right());
                        case PhysicalPlan.Union u -> add(u.left(),u.right());
                        case PhysicalPlan.Values v -> {add(v.variables());for(var row:v.bindings())add(row.values());}
                        case PhysicalPlan.Unit ignored -> { }
                        case PhysicalPlan.Scan scan -> add(scan.relation(), scan.path());
                        case PhysicalPlan.Join join -> add(join.left(), join.right(), join.distinct(), join.algorithm(), join.buildSide());
                        case PhysicalPlan.CompatibilityJoin join -> add(join.left(), join.right(),join.condition());
                    }
                }
                case LogicalPlan plan -> {
                    switch (plan) {
                        case LogicalPlan.Order o -> add(o.input(),o.keys());
                        case LogicalPlan.Filter f -> add(f.input(),f.condition());
                        case LogicalPlan.Extend e -> add(e.input(),e.variable(),e.expression());
                        case LogicalPlan.Minus m -> add(m.left(),m.right());
                        case LogicalPlan.Union u -> add(u.left(),u.right());
                        case LogicalPlan.Values v -> {add(v.variables());for(var row:v.rows())add(row.values());}
                        case LogicalPlan.Unit ignored -> { }
                        case LogicalPlan.Match match -> add(match.graph(), match.subject(), match.predicate(), match.object());
                        case LogicalPlan.PropertyMatch match -> add(match.pattern());
                        case LogicalPlan.Join join -> add(join.left(), join.right());
                        case LogicalPlan.LeftJoin join -> add(join.left(), join.right(),join.condition());
                        case LogicalPlan.Project project -> add(project.input(), project.variables());
                        case LogicalPlan.GraphProject project -> add(project.input(), project.items());
                        case LogicalPlan.Distinct distinct -> add(distinct.input());
                        case LogicalPlan.Slice slice -> add(slice.input());
                    }
                }
                default -> exceeded = true;
            }
        }
        return exceeded || bytes > limit ? Long.MAX_VALUE : bytes;
    }
}
