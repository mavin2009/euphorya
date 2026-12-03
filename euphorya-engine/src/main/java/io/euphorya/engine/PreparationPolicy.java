package io.euphorya.engine;

/** Per-engine limits shared by syntax and physical-plan compilation. */
public record PreparationPolicy(int maxActive, int maxWaiting) {
    public PreparationPolicy {
        if (maxActive < 1 || maxWaiting < 0)
            throw new IllegalArgumentException("Preparation needs positive active and nonnegative waiting limits");
    }

    public static PreparationPolicy defaults() {
        return new PreparationPolicy(Math.max(1, Math.min(8, Runtime.getRuntime().availableProcessors())), 64);
    }
}
