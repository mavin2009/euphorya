package io.euphorya.model;

import java.util.Map;
import java.util.Optional;

/** A missing binding (SPARQL UNBOUND) differs from the explicit Cypher Null value.
 * This transport deliberately offers no language-independent merge/equality operator.
 */
public record QueryRow(Map<String, QueryValue> values) {
    public QueryRow { values = Map.copyOf(values); }
    public Optional<QueryValue> get(String name) { return Optional.ofNullable(values.get(name)); }
    public static QueryRow fromRdf(Binding binding) { return new QueryRow(Map.copyOf(binding.values())); }
}
