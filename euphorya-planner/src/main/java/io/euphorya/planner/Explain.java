package io.euphorya.planner;

import java.util.Locale;

public final class Explain {
    private Explain() {}
    public static String text(PhysicalPlan plan) { return render(plan, ""); }
    private static String render(PhysicalPlan plan, String indent) {
        String label = switch (plan) {
            case PhysicalPlan.Unit ignored -> "UNIT";
            case PhysicalPlan.Scan s -> "SCAN " + s.relation().id() + " via " + s.path().id()
                    + " lookupSetup=" + s.path().lookupSetupCost() + " columns=" + s.variables().stream().sorted().toList();
            case PhysicalPlan.CompatibilityJoin j -> (j.optional() ? "LEFT_COMPATIBILITY_JOIN" : "COMPATIBILITY_JOIN")
                    + (j.indexed() ? " indexed" : " nested");
            case PhysicalPlan.Join j -> j.algorithm() + " build=" + j.buildSide();
        };
        String line = indent + String.format(Locale.ROOT, "%s rows=%.2f cost=%.2f peakBytes=%.0f%n", label, plan.rows(), plan.cost(), plan.peakMemoryBytes());
        if (plan instanceof PhysicalPlan.CompatibilityJoin j)
            return line + render(j.left(), indent + "  ") + render(j.right(), indent + "  ");
        return plan instanceof PhysicalPlan.Join j ? line + render(j.left(), indent + "  ") + render(j.right(), indent + "  ") : line;
    }
}
