package io.euphorya.engine.internal.compile;
import io.euphorya.engine.*;

import io.euphorya.algebra.LogicalPlan;
import io.euphorya.planner.*;
import io.euphorya.source.*;
import java.util.*;

/** Metadata-only planning of maximal BGP islands; never reorders across OPTIONAL.
 * Mutable state belongs to a single compile call, not the prepared-query cache.
 */
final class RdfRegionPlanner {
    private final RdfDataset dataset;
    private final PlannerOptions options;
    private final QueryBudget budget;
    private final Map<String,ScanSource> sources = new LinkedHashMap<>();
    private long candidates;
    private boolean fallback;
    private final List<String> reasons = new ArrayList<>();
    RdfRegionPlanner(RdfDataset dataset, PlannerOptions options, QueryBudget budget) {
        this.dataset=dataset; this.options=options; this.budget=budget;
    }
    Map<String,ScanSource> sources() { return sources; }
    PlanningResult plan(LogicalPlan region, Set<String> projected) {
        var patterns = new ArrayList<LogicalPlan.Match>();
        collect(region,patterns); // Validate the entire region and global pattern limit before source resolution.
        var plan = region(region, projected);
        return new PlanningResult(plan,candidates,fallback,String.join("; ",reasons));
    }
    static boolean isBgp(LogicalPlan plan) {
        return switch (plan) {
            case LogicalPlan.Match ignored -> true;
            case LogicalPlan.Unit ignored -> true;
            case LogicalPlan.Join j -> isBgp(j.left()) && isBgp(j.right());
            default -> false;
        };
    }
    private PhysicalPlan region(LogicalPlan plan, Set<String> projected) {
        budget.check();
        if (isBgp(plan)) return bgp(plan,projected);
        // VALUES at the front of a left-deep parser tree must not force every subsequent
        // triple into a separate one-scan planning island. Inner joins remain associative;
        // leave VALUES as compatibility-aware operators so UNDEF and duplicate bags survive.
        if(plan instanceof LogicalPlan.Join && matchValuesIsland(plan)){
            var matches=new ArrayList<LogicalPlan.Match>();collect(plan,matches);
            var values=new ArrayList<LogicalPlan.Values>();collectValues(plan,values);
            LogicalPlan patterns=new LogicalPlan.Unit();
            for(var match:matches)patterns=new LogicalPlan.Join(patterns,match);
            var result=bgp(patterns,null);
            for(var value:values)result=innerJoin(result,new PhysicalPlan.Values(value.variables(),value.rows()));
            reasons.add("BGP search preserved around VALUES");return result;
        }
        return switch (plan) {
            case LogicalPlan.Order o -> ordered(o);
            case LogicalPlan.Project p -> new PhysicalPlan.Modify(region(p.input(),null),new io.euphorya.algebra.SolutionModifier.Project(p.variables()));
            case LogicalPlan.Distinct d -> new PhysicalPlan.Modify(region(d.input(),null),new io.euphorya.algebra.SolutionModifier.Distinct());
            case LogicalPlan.Slice s -> new PhysicalPlan.Modify(limitOrder(region(s.input(),null),s.offset(),s.limit()),new io.euphorya.algebra.SolutionModifier.Slice(s.offset(),s.limit()));
            case LogicalPlan.Filter f -> new PhysicalPlan.Filter(
                    options.predicatePushdown()&&isBgp(f.input())?bgp(f.input(),filterProjection(projected,f.condition()),conjuncts(f.condition())):region(f.input(),null),f.condition());
            case LogicalPlan.Extend e -> new PhysicalPlan.Extend(region(e.input(),null),e.variable(),e.expression());
            case LogicalPlan.Minus m -> new PhysicalPlan.Minus(region(m.left(),null),region(m.right(),null));
            case LogicalPlan.Union u -> new PhysicalPlan.Union(region(u.left(),null),region(u.right(),null));
            case LogicalPlan.Values v -> new PhysicalPlan.Values(v.variables(),v.rows());
            case LogicalPlan.LeftJoin j -> {
                var joined=join(region(j.left(),null),region(j.right(),null),true);
                yield new PhysicalPlan.CompatibilityJoin(joined.left(),joined.right(),true,joined.indexed(),joined.rows(),joined.cost(),j.condition());
            }
            case LogicalPlan.Join j -> innerJoin(region(j.left(),null),region(j.right(),null));
            default -> throw new UnsupportedOperationException("Unsupported RDF region: " + plan.getClass().getSimpleName());
        };
    }
    private PhysicalPlan ordered(LogicalPlan.Order order) {
        LogicalPlan input=order.input();var filters=new ArrayList<io.euphorya.algebra.RdfExpression>();
        while(input instanceof LogicalPlan.Filter f){filters.add(f.condition());input=f.input();}
        if(isBgp(input)) {
            var matches=new ArrayList<LogicalPlan.Match>();collect(input,matches);
            if(matches.size()==1) {
                var source=dataset.orderedSource(matches.getFirst(),order.keys(),filters);
                if(source.isPresent()) {
                    var scan=source.get();String id="ordered-"+sources.size();sources.put(id,scan);
                    var stats=scan.statistics();var path=new Relation.AccessPath("ordered-posting-scan",stats.estimatedRows(),scan.scanCost(),128L+192L*scan.variables().size(),stats.distinct());
                    PhysicalPlan result=new PhysicalPlan.Scan(new Relation(id,scan.variables(),List.of(path)),path);
                    for(var filter:filters)result=new PhysicalPlan.Filter(result,filter);
                    reasons.add("persisted ordering; residual filters preserved; downstream slice may stop scan");return result;
                }
            }
        }
        return new PhysicalPlan.Modify(region(order.input(),null),new io.euphorya.algebra.SolutionModifier.Order(order.keys(),Long.MAX_VALUE));
    }
    private static boolean matchValuesIsland(LogicalPlan plan){
        return switch(plan){
            case LogicalPlan.Match ignored -> true;case LogicalPlan.Unit ignored -> true;case LogicalPlan.Values ignored -> true;
            case LogicalPlan.Join j -> matchValuesIsland(j.left())&&matchValuesIsland(j.right());default -> false;
        };
    }
    private static void collectValues(LogicalPlan plan,List<LogicalPlan.Values> values){
        if(plan instanceof LogicalPlan.Values v)values.add(v);
        else if(plan instanceof LogicalPlan.Join j){collectValues(j.left(),values);collectValues(j.right(),values);}
    }
    private PhysicalPlan innerJoin(PhysicalPlan left,PhysicalPlan right){
        if(left.definitelyBoundVariables().equals(left.variables())&&right.definitelyBoundVariables().equals(right.variables())){
            reasons.add("costed join of fully bound algebra regions");
            return new JoinCostModel().choose(left,right,options);
        }
        return join(left,right,false);
    }
    private PhysicalPlan.CompatibilityJoin join(PhysicalPlan left, PhysicalPlan right, boolean optional) {
        boolean indexed = false;
        double probeCost = right.cost(); double setupCost=0;
        if (options.indexedJoins() && right instanceof PhysicalPlan.Scan scan) {
            for (var path : scan.relation().paths()) {
                if (!path.lookupKeys().isEmpty() && left.definitelyBoundVariables().containsAll(path.lookupKeys())
                        && path.lookupSetupCost()+left.rows()*path.lookupCost() < setupCost+left.rows()*probeCost) {
                    right = new PhysicalPlan.Scan(scan.relation(),path);
                    probeCost = path.lookupCost(); setupCost=path.lookupSetupCost();indexed = true;
                }
            }
        }
        // Conservative upper bounds until conditional selectivity and null fractions are available.
        double rows = Math.min(1e100,left.rows() * (optional ? Math.max(1,right.rows()) : right.rows()));
        double cost = Math.min(1e100,left.cost() + setupCost + left.rows() * probeCost + rows);
        reasons.add((optional ? "OPTIONAL" : "nullable inner join") + " compatibility boundary");
        return new PhysicalPlan.CompatibilityJoin(left,right,optional,indexed,rows,cost);
    }
    private PhysicalPlan bgp(LogicalPlan plan, Set<String> projected) {
        return bgp(plan,projected,List.of());
    }
    private PhysicalPlan bgp(LogicalPlan plan,Set<String> projected,List<io.euphorya.algebra.RdfExpression> predicates) {
        var patterns = new ArrayList<LogicalPlan.Match>(); collect(plan,patterns);
        var scans = new ArrayList<ScanSource>();
        for (var pattern : patterns) { budget.check(); scans.add(dataset.source(pattern)); }
        for(var predicate:predicates){
            budget.check();
            var required=predicate.variables();
            // All BGP scan variables are bound. Never push through OPTIONAL/UNION/MINUS or assignment scopes.
            for(int i=0;i<scans.size();i++)if(scans.get(i).variables().containsAll(required)){
                var fixed=exactBinding(predicate);
                scans.set(i,new io.euphorya.source.support.FilteredScanSource(scans.get(i),fixed,row->io.euphorya.runtime.RdfExpressions.test(predicate,row)));
                reasons.add(fixed.isEmpty()?"scan residual pushed before joins":"exact RDF term binding pushed into scan");
                break;
            }
        }
        if (projected != null) pruneOutputs(scans,projected);
        var relations = new ArrayList<Relation>();
        for (var source : scans) {
            budget.check();
            String id = "pattern-" + sources.size(); sources.put(id,source);
            var stats = source.statistics(); long width = 128L + 192L * source.variables().size();
            var paths = new ArrayList<Relation.AccessPath>();
            paths.add(new Relation.AccessPath("posting-scan",stats.estimatedRows(),source.scanCost(),width,stats.distinct()));
            for (String variable : new TreeSet<>(source.lookupVariables()))
                paths.add(new Relation.AccessPath("lookup:"+variable,stats.estimatedRows(),source.scanCost()+1d,
                        width,stats.distinct(),Set.of(variable),source.lookupCost(variable),source.lookupSetupCost(variable),source.maxBatchSize(),source.batchLookupCost(variable)));
            relations.add(new Relation(id,source.variables(),paths));
        }
        var result = new CostPlanner().optimize(relations,options); budget.check();
        candidates += result.candidates(); fallback |= result.usedFallback(); reasons.add(result.reason());
        return result.plan();
    }
    static PhysicalPlan limitOrder(PhysicalPlan input,long offset,long limit){
        long count=limit>Long.MAX_VALUE-offset?Long.MAX_VALUE:offset+limit;
        if(input instanceof PhysicalPlan.Modify m){
            if(m.modifier() instanceof io.euphorya.algebra.SolutionModifier.Order o)
                return new PhysicalPlan.Modify(m.input(),new io.euphorya.algebra.SolutionModifier.Order(o.keys(),Math.min(o.maxRows(),count)));
            if(m.modifier() instanceof io.euphorya.algebra.SolutionModifier.Project)
                return new PhysicalPlan.Modify(limitOrder(m.input(),offset,limit),m.modifier());
        }
        return input;
    }
    private static Set<String> filterProjection(Set<String> projected,io.euphorya.algebra.RdfExpression expression){
        if(projected==null)return null;
        var required=new HashSet<>(projected);required.addAll(expression.variables());return required;
    }
    private static List<io.euphorya.algebra.RdfExpression> conjuncts(io.euphorya.algebra.RdfExpression expression){
        if(expression instanceof io.euphorya.algebra.RdfExpression.Call c&&c.op()==io.euphorya.algebra.RdfExpression.Op.AND){
            var result=new ArrayList<io.euphorya.algebra.RdfExpression>();
            for(var child:c.arguments())result.addAll(conjuncts(child));return result;
        }
        return List.of(expression);
    }
    private static Map<String,io.euphorya.model.QueryValue> exactBinding(io.euphorya.algebra.RdfExpression expression){
        if(expression instanceof io.euphorya.algebra.RdfExpression.Call c
                &&(c.op()==io.euphorya.algebra.RdfExpression.Op.SAME_TERM||c.op()==io.euphorya.algebra.RdfExpression.Op.EQ)){
            for(int i=0;i<2;i++)if(c.arguments().get(i) instanceof io.euphorya.algebra.RdfExpression.Variable variable
                    &&c.arguments().get(1-i) instanceof io.euphorya.algebra.RdfExpression.Constant constant
                    &&(c.op()==io.euphorya.algebra.RdfExpression.Op.SAME_TERM||constant.value() instanceof io.euphorya.model.Term.Iri))
                return Map.of(variable.name(),constant.value());
        }
        return Map.of();
    }
    private static void pruneOutputs(List<ScanSource> sources, Set<String> projected) {
        var occurrences = new HashMap<String,Integer>();
        for (var source : sources) for (String variable : source.variables()) occurrences.merge(variable,1,Integer::sum);
        for (int i=0;i<sources.size();i++) {
            var source=sources.get(i); var required=new HashSet<String>();
            for (String variable:source.variables()) if (projected.contains(variable)||occurrences.get(variable)>1) required.add(variable);
            sources.set(i,source.project(required));
        }
    }
    private static void collect(LogicalPlan plan,List<LogicalPlan.Match> result) {
        switch (plan) {
            case LogicalPlan.Match m -> {
                if (result.size()>=256) throw new IllegalArgumentException("RDF query exceeds 256 patterns");
                result.add(m);
            }
            case LogicalPlan.Join j -> { collect(j.left(),result); collect(j.right(),result); }
            case LogicalPlan.LeftJoin j -> { collect(j.left(),result); collect(j.right(),result); }
            case LogicalPlan.Minus m -> {collect(m.left(),result);collect(m.right(),result);}
            case LogicalPlan.Union u -> {collect(u.left(),result);collect(u.right(),result);}
            case LogicalPlan.Order o -> collect(o.input(),result);
            case LogicalPlan.Project p -> collect(p.input(),result);
            case LogicalPlan.Distinct d -> collect(d.input(),result);
            case LogicalPlan.Slice s -> collect(s.input(),result);
            case LogicalPlan.Filter f -> collect(f.input(),result);
            case LogicalPlan.Extend e -> collect(e.input(),result);
            case LogicalPlan.Values ignored -> { }
            case LogicalPlan.Unit ignored -> { }
            default -> throw new UnsupportedOperationException("Unsupported RDF region: "+plan.getClass().getSimpleName());
        }
    }
}
