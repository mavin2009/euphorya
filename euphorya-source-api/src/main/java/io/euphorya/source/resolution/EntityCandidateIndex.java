package io.euphorya.source.resolution;

import io.euphorya.source.QueryBudget;
import java.util.List;

/** Candidate retrieval never decides identity. A truncated search cannot authorize linking. */
public interface EntityCandidateIndex extends AutoCloseable {
    record Candidates(List<Integer> profiles, boolean complete) {
        public Candidates { profiles = List.copyOf(profiles); }
    }
    @FunctionalInterface interface Factory {
        EntityCandidateIndex build(List<EntityProfile> profiles, QueryBudget budget);
    }
    Candidates find(EntityProfile profile, boolean identifiersOnly, int limit, QueryBudget budget);
    @Override void close();
}
