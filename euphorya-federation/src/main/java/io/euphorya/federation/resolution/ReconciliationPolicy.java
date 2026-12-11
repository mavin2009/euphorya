package io.euphorya.federation.resolution;

import io.euphorya.model.Term;

/** Explicit acceptance policy. Similarity is a heuristic evidence score, not a probability. */
public record ReconciliationPolicy(Term.Iri namespace, double nameThreshold, int minimumContext,
                                   int maxMentions, int maxProfiles, int maxCandidates) {
    public ReconciliationPolicy {
        if(namespace==null || !Double.isFinite(nameThreshold) || nameThreshold<0.5 || nameThreshold>1
                || minimumContext<2 || minimumContext>16 || maxMentions<1 || maxMentions>1_000_000
                || maxProfiles<1 || maxProfiles>100_000 || maxCandidates<2 || maxCandidates>1024)
            throw new IllegalArgumentException("Invalid reconciliation policy");
    }
    public static ReconciliationPolicy defaults(Term.Iri namespace) {
        return new ReconciliationPolicy(namespace,.72,2,100_000,20_000,128);
    }
    public String version(){return "evidence-v1:"+nameThreshold+":"+minimumContext;}
}
