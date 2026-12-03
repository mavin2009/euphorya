package io.euphorya.model;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/** Missing keys mean UNBOUND; a binding never contains Java null values. */
public record Binding(Map<String, Term> values) {
    public Binding { values = Map.copyOf(values); }
    public Optional<Binding> merge(Binding other) {
        var merged = new HashMap<>(values);
        for (var entry : other.values.entrySet()) {
            var previous = merged.putIfAbsent(entry.getKey(), entry.getValue());
            if (previous != null && !previous.equals(entry.getValue())) return Optional.empty();
        }
        return Optional.of(new Binding(merged));
    }
}
