package io.euphorya.source.resolution;

import io.euphorya.model.Term;
import java.util.Objects;

/** Stable occurrence ID, source generation/location and original text, including document spans. */
public record EntityMention(Term.Iri id, Term.Iri source, String generation, String location,
                            String role, String text, EntityProfile profile) {
    public EntityMention {
        Objects.requireNonNull(id); Objects.requireNonNull(source); Objects.requireNonNull(profile);
        for (var s : new String[]{generation,location,role,text})
            if (s == null || s.isBlank() || s.length() > 4096) throw new IllegalArgumentException("Mention provenance required and bounded");
        if (profile.existingEntity().isPresent()) throw new IllegalArgumentException("Mentions cannot declare existing canonical identities");
    }
}
