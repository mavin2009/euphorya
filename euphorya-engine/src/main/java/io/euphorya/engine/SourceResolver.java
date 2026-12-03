package io.euphorya.engine;

import io.euphorya.algebra.ParsedQuery;
import io.euphorya.planner.Relation;
import io.euphorya.source.Catalog;
import java.util.List;

/** Resolve a pure inner-join region. Multiple contributing sources require a complete
 * union/dedup relation; never choose the cheapest contributing source and omit the rest.
 */
public interface SourceResolver {
    List<Relation> resolve(ParsedQuery region, Catalog catalog);
}
