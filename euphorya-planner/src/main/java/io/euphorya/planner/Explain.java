package io.euphorya.planner;

import java.util.Locale;

public final class Explain {
    private Explain() {}
    public static String text(PhysicalPlan plan) { return render(plan, ""); }
    private static String render(PhysicalPlan plan, String indent) {
        String label = switch (plan) {
            case PhysicalPlan.Unit ignored -> "UNIT";
            case PhysicalPlan.Modify m -> "MODIFY "+m.modifier();
            case PhysicalPlan.Filter f -> "FILTER "+f.condition();
            case PhysicalPlan.Extend e -> "EXTEND "+e.variable();
            case PhysicalPlan.Minus ignored -> "MINUS";
            case PhysicalPlan.Union ignored -> "UNION";
            case PhysicalPlan.Values ignored -> "VALUES";
            case PhysicalPlan.Scan s -> "SCAN " + s.relation().id() + " via " + s.path().id()
                    + " lookupSetup=" + s.path().lookupSetupCost() + " columns=" + s.variables().stream().sorted().toList();
            case PhysicalPlan.CompatibilityJoin j -> (j.optional() ? "LEFT_COMPATIBILITY_JOIN" : "COMPATIBILITY_JOIN")
                    + (j.indexed() ? " indexed" : " nested");
            case PhysicalPlan.Join j -> j.algorithm() + " build=" + j.buildSide();
        };
        String line = indent + String.format(Locale.ROOT, "%s rows=%.2f cost=%.2f peakBytes=%.0f%n", label, plan.rows(), plan.cost(), plan.peakMemoryBytes());
        if(plan instanceof PhysicalPlan.Modify m)return line+render(m.input(),indent+"  ");
        if(plan instanceof PhysicalPlan.Filter f)return line+render(f.input(),indent+"  ");
        if(plan instanceof PhysicalPlan.Extend e)return line+render(e.input(),indent+"  ");
        if(plan instanceof PhysicalPlan.Minus m)return line+render(m.left(),indent+"  ")+render(m.right(),indent+"  ");
        if(plan instanceof PhysicalPlan.Union u)return line+render(u.left(),indent+"  ")+render(u.right(),indent+"  ");
        if (plan instanceof PhysicalPlan.CompatibilityJoin j)
            return line + render(j.left(), indent + "  ") + render(j.right(), indent + "  ");
        return plan instanceof PhysicalPlan.Join j ? line + render(j.left(), indent + "  ") + render(j.right(), indent + "  ") : line;
    }
}
