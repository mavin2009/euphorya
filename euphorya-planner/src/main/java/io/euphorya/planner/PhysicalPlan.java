package io.euphorya.planner;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

public sealed interface PhysicalPlan {
    double rows();
    double cost();
    long rowBytes();
    Set<String> variables();
    Map<String, Double> distinct();
    /** Variables present in every emitted solution, as distinct from possibly bound output variables. */
    default Set<String> definitelyBoundVariables() {
        return switch (this) {
            case Unit ignored -> Set.of();
            case Modify m -> {var names=new HashSet<>(m.input().definitelyBoundVariables());names.retainAll(m.variables());yield Set.copyOf(names);}
            case Filter f -> f.input().definitelyBoundVariables();
            case Extend e -> e.input().definitelyBoundVariables();
            case Minus m -> m.left().definitelyBoundVariables();
            case Values v -> {
                var bound=new HashSet<>(v.variables());for(var row:v.bindings())bound.retainAll(row.values().keySet());yield Set.copyOf(bound);
            }
            case Union u -> {
                var bound=new HashSet<>(u.left().definitelyBoundVariables());bound.retainAll(u.right().definitelyBoundVariables());yield Set.copyOf(bound);
            }
            case Scan s -> s.variables();
            case Join j -> j.variables(); // Fully bound BGP joins only; executor validates this invariant.
            case CompatibilityJoin j -> {
                var bound = new HashSet<>(j.left().definitelyBoundVariables());
                if (!j.optional()) bound.addAll(j.right().definitelyBoundVariables());
                yield Set.copyOf(bound);
            }
        };
    }
    default double peakMemoryBytes() { return 0; }
    record Modify(PhysicalPlan input,io.euphorya.algebra.SolutionModifier modifier) implements PhysicalPlan {
        public Modify {java.util.Objects.requireNonNull(input);java.util.Objects.requireNonNull(modifier);}
        public double rows(){return modifier instanceof io.euphorya.algebra.SolutionModifier.Slice s?Math.min(s.limit(),Math.max(0,input.rows()-s.offset())):input.rows();}
        public double cost(){return Math.min(1e100,input.cost()+input.rows());}
        public long rowBytes(){return input.rowBytes();}
        public Set<String> variables(){return modifier instanceof io.euphorya.algebra.SolutionModifier.Project p?Set.copyOf(p.variables()):input.variables();}
        public Map<String,Double> distinct(){var d=new java.util.HashMap<>(input.distinct());d.keySet().retainAll(variables());d.replaceAll((k,v)->Math.min(v,rows()));return Map.copyOf(d);}
        public double peakMemoryBytes(){
            if(modifier instanceof io.euphorya.algebra.SolutionModifier.Order o)return input.peakMemoryBytes()+Math.min(o.maxRows(),input.rows())*(rowBytes()+256d+256d*o.keys().size());
            if(modifier instanceof io.euphorya.algebra.SolutionModifier.Distinct)return input.peakMemoryBytes()+input.rows()*(rowBytes()+128d);
            return input.peakMemoryBytes();
        }
    }
    record Filter(PhysicalPlan input,io.euphorya.algebra.RdfExpression condition) implements PhysicalPlan {
        public Filter {java.util.Objects.requireNonNull(input);java.util.Objects.requireNonNull(condition);}
        public double rows(){return input.rows();}
        public double cost(){return Math.min(1e100,input.cost()+input.rows());}
        public long rowBytes(){return input.rowBytes();}
        public Set<String> variables(){return input.variables();}
        public Map<String,Double> distinct(){return input.distinct();}
        public double peakMemoryBytes(){return input.peakMemoryBytes();}
    }
    record Extend(PhysicalPlan input,String variable,io.euphorya.algebra.RdfExpression expression) implements PhysicalPlan {
        public Extend {java.util.Objects.requireNonNull(input);java.util.Objects.requireNonNull(variable);java.util.Objects.requireNonNull(expression);}
        public double rows(){return input.rows();}
        public double cost(){return Math.min(1e100,input.cost()+input.rows());}
        public long rowBytes(){return input.rowBytes()+192;}
        public Set<String> variables(){var names=new HashSet<>(input.variables());names.add(variable);return Set.copyOf(names);}
        public Map<String,Double> distinct(){return input.distinct();}
        public double peakMemoryBytes(){return input.peakMemoryBytes();}
    }
    record Values(Set<String> variables,java.util.List<io.euphorya.model.QueryRow> bindings) implements PhysicalPlan {
        public Values {var validated=new io.euphorya.algebra.LogicalPlan.Values(variables,bindings);variables=validated.variables();bindings=validated.rows();}
        public double rows(){return bindings.size();}
        public double cost(){return rows();}
        public long rowBytes(){return 128L+192L*variables.size();}
        public Map<String,Double> distinct(){return Map.of();}
    }
    record Minus(PhysicalPlan left,PhysicalPlan right) implements PhysicalPlan {
        public Minus {java.util.Objects.requireNonNull(left);java.util.Objects.requireNonNull(right);}
        public double rows(){return left.rows();}
        public double cost(){return Math.min(1e100,left.cost()+left.rows()*right.cost());}
        public long rowBytes(){return left.rowBytes();}
        public Set<String> variables(){return left.variables();}
        public Map<String,Double> distinct(){return left.distinct();}
        public double peakMemoryBytes(){return left.peakMemoryBytes()+left.rowBytes()+right.peakMemoryBytes();}
    }
    record Union(PhysicalPlan left,PhysicalPlan right) implements PhysicalPlan {
        public Union {java.util.Objects.requireNonNull(left);java.util.Objects.requireNonNull(right);}
        public double rows(){return Math.min(1e100,left.rows()+right.rows());}
        public double cost(){return Math.min(1e100,left.cost()+right.cost());}
        public long rowBytes(){return Math.max(left.rowBytes(),right.rowBytes());}
        public Set<String> variables(){var names=new HashSet<>(left.variables());names.addAll(right.variables());return Set.copyOf(names);}
        public Map<String,Double> distinct(){return Map.of();}
        public double peakMemoryBytes(){return Math.max(left.peakMemoryBytes(),right.peakMemoryBytes());}
    }
    record Unit() implements PhysicalPlan {
        @Override public double rows() { return 1; }
        @Override public double cost() { return 0; }
        @Override public long rowBytes() { return 0; }
        @Override public Set<String> variables() { return Set.of(); }
        @Override public Map<String, Double> distinct() { return Map.of(); }
    }
    record Scan(Relation relation, Relation.AccessPath path) implements PhysicalPlan {
        @Override public double rows() { return path.rows(); }
        @Override public double cost() { return path.cost(); }
        @Override public long rowBytes() { return path.rowBytes(); }
        @Override public Set<String> variables() { return relation.variables(); }
        @Override public Map<String, Double> distinct() { return path.distinct(); }
    }
    /** RDF solution compatibility: absent bindings are compatible with any term.
     * Indexed execution is legal only for a fully bound right scan and guaranteed left keys.
     */
    record CompatibilityJoin(PhysicalPlan left, PhysicalPlan right, boolean optional, boolean indexed,
                             double rows, double cost, java.util.Optional<io.euphorya.algebra.RdfExpression> condition) implements PhysicalPlan {
        public CompatibilityJoin(PhysicalPlan left,PhysicalPlan right,boolean optional,boolean indexed,double rows,double cost){this(left,right,optional,indexed,rows,cost,java.util.Optional.empty());}
        public CompatibilityJoin { java.util.Objects.requireNonNull(condition); java.util.Objects.requireNonNull(left); java.util.Objects.requireNonNull(right); }
        @Override public long rowBytes() { return Math.addExact(left.rowBytes(), right.rowBytes()); }
        @Override public Set<String> variables() {
            var vars = new HashSet<>(left.variables()); vars.addAll(right.variables()); return Set.copyOf(vars);
        }
        @Override public Map<String, Double> distinct() {
            var values = new java.util.HashMap<>(left.distinct());
            right.distinct().forEach((k,v) -> values.merge(k,v,Math::max));
            values.replaceAll((k,v) -> Math.min(v,rows)); return Map.copyOf(values);
        }
        @Override public double peakMemoryBytes() {
            return Math.max(left.peakMemoryBytes(), left.rowBytes() + right.peakMemoryBytes());
        }
    }
    enum Algorithm { HASH, SPILL_HASH, NESTED_LOOP, INDEX_NESTED_LOOP, BATCHED_INDEX_NESTED_LOOP, MEMOIZED_INDEX_NESTED_LOOP, INDEX_SEMI_JOIN }
    enum BuildSide { LEFT, RIGHT, NONE }
    record Join(PhysicalPlan left, PhysicalPlan right, Algorithm algorithm,
                double rows, double cost, Map<String, Double> distinct,
                BuildSide buildSide, double peakMemoryBytes) implements PhysicalPlan {
        public Join(PhysicalPlan left, PhysicalPlan right, Algorithm algorithm,
                    double rows, double cost, Map<String, Double> distinct) {
            this(left, right, algorithm, rows, cost, distinct,
                    algorithm == Algorithm.HASH ? BuildSide.RIGHT : BuildSide.NONE, 0);
        }
        public Join { distinct = Map.copyOf(distinct); }
        @Override public long rowBytes() {
            return algorithm == Algorithm.INDEX_SEMI_JOIN ? left.rowBytes() : Math.addExact(left.rowBytes(), right.rowBytes());
        }
        @Override public Set<String> variables() {
            if (algorithm == Algorithm.INDEX_SEMI_JOIN) return left.variables();
            var vars = new HashSet<>(left.variables()); vars.addAll(right.variables()); return Set.copyOf(vars);
        }
    }
}
