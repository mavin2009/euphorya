package io.euphorya.source.resolution;

import io.euphorya.model.Term;
import java.util.*;

/** Identity evidence only. Roles and document locations belong to mentions, not identities.
 * Identifier keys name a scheme (and jurisdiction where necessary); values are case sensitive.
 * Context keys should represent independent evidence, not copies of the same field.
 */
public record EntityProfile(Term.Iri type, Set<String> names, Map<String,String> identifiers,
                            Map<String,String> context, Optional<Term.Iri> existingEntity) {
    public EntityProfile {
        Objects.requireNonNull(type); Objects.requireNonNull(existingEntity);
        names = Set.copyOf(names); identifiers = Map.copyOf(identifiers); context = Map.copyOf(context);
        if (names.isEmpty() || names.size() > 8 || identifiers.size() > 16 || context.size() > 16)
            throw new IllegalArgumentException("Invalid entity evidence width");
        for (var name : names) {valid(name, 512);if(EntityNames.normalize(name).isEmpty())throw new IllegalArgumentException("Names require letters or digits");}
        for (var values : List.of(identifiers, context)) values.forEach((k,v) -> { valid(k,128); valid(v,512); });
        for(var value:context.values())if(EntityNames.normalize(value).isEmpty())throw new IllegalArgumentException("Context requires letters or digits");
        valid(type.value(), 2048); existingEntity.ifPresent(i -> valid(i.value(),2048));
    }
    private static void valid(String s, int limit) {
        if (s == null || s.isBlank() || s.length() > limit) throw new IllegalArgumentException("Missing or oversized entity evidence");
    }
}
