package io.euphorya.source;

import java.util.Locale;

/** Explicit entailment scope. OWL2_RL_CORE is a rule subset, not full OWL 2 RL conformance. */
public enum InferenceProfile {
    RDFS, OWL2_RL_CORE;
    public static InferenceProfile parse(String value) {
        return switch(value.toLowerCase(Locale.ROOT)) {
            case "rdfs" -> RDFS;
            case "owl2-rl-core" -> OWL2_RL_CORE;
            default -> throw new IllegalArgumentException("inference.profile must be rdfs or owl2-rl-core; full OWL 2 RL is not yet implemented");
        };
    }
}
