package io.euphorya.planner;

/** Per-call search limits. Candidate budget bounds expensive DP; fallback is deterministic. */
public record PlannerOptions(long memoryBytes, int maxDpRelations, long maxCandidates, boolean indexedJoins,
                             boolean memoizedJoins, boolean distinctExistenceJoins, boolean projectionPushdown, boolean batchedJoins, boolean predicatePushdown) {
    public PlannerOptions(long memoryBytes,int maxDpRelations,long maxCandidates,boolean indexedJoins,
                          boolean memoizedJoins,boolean distinctExistenceJoins,boolean projectionPushdown,boolean batchedJoins) {
        this(memoryBytes,maxDpRelations,maxCandidates,indexedJoins,memoizedJoins,distinctExistenceJoins,projectionPushdown,batchedJoins,true);
    }
    public PlannerOptions(long memoryBytes, int maxDpRelations, long maxCandidates, boolean indexedJoins,
                          boolean memoizedJoins, boolean distinctExistenceJoins, boolean projectionPushdown) {
        this(memoryBytes,maxDpRelations,maxCandidates,indexedJoins,memoizedJoins,distinctExistenceJoins,projectionPushdown,true);
    }
    public PlannerOptions(long memoryBytes, int maxDpRelations, long maxCandidates, boolean indexedJoins,
                          boolean memoizedJoins, boolean distinctExistenceJoins) {
        this(memoryBytes, maxDpRelations, maxCandidates, indexedJoins, memoizedJoins, distinctExistenceJoins, true);
    }
    public PlannerOptions(long memoryBytes, int maxDpRelations, long maxCandidates, boolean indexedJoins, boolean memoizedJoins) {
        this(memoryBytes, maxDpRelations, maxCandidates, indexedJoins, memoizedJoins, true);
    }
    public PlannerOptions(long memoryBytes, int maxDpRelations, long maxCandidates, boolean indexedJoins) {
        this(memoryBytes, maxDpRelations, maxCandidates, indexedJoins, true);
    }
    public PlannerOptions {
        if (memoryBytes <= 0 || maxDpRelations < 1 || maxDpRelations > 12 || maxCandidates < 1)
            throw new IllegalArgumentException("Invalid planner budget");
    }
    public static PlannerOptions defaults(long memoryBytes) { return new PlannerOptions(memoryBytes, 10, 100_000, true); }
}
