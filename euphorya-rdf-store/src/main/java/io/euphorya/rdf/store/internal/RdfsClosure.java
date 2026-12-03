package io.euphorya.rdf.store.internal;

import io.euphorya.model.*;
import io.euphorya.source.QueryBudget;
import io.euphorya.source.RdfGraphStore;
import java.util.*;

/** Graph-local RDFS subset: hierarchy transitivity, type/property propagation, domain and resource range. */
public final class RdfsClosure {
    private RdfsClosure() {}
    private static final Term.Iri TYPE = iri("http://www.w3.org/1999/02/22-rdf-syntax-ns#type");
    private static final Term.Iri SUBCLASS = iri("http://www.w3.org/2000/01/rdf-schema#subClassOf");
    private static final Term.Iri SUBPROPERTY = iri("http://www.w3.org/2000/01/rdf-schema#subPropertyOf");
    private static final Term.Iri DOMAIN = iri("http://www.w3.org/2000/01/rdf-schema#domain");
    private static final Term.Iri RANGE = iri("http://www.w3.org/2000/01/rdf-schema#range");
    private static Term.Iri iri(String value) { return new Term.Iri(value); }
    private record Key(Optional<Term> graph, Term property, Term subject) {}
    public static Set<Quad> compute(Set<Quad> asserted,int maxQuads,QueryBudget budget) {
        var all = new LinkedHashSet<Quad>(asserted); long bytes = all.stream().mapToLong(RdfsClosure::charge).sum();
        if (bytes > budget.memoryBytes()) throw new RdfGraphStore.LimitExceeded("Inference memory budget exceeded");
        boolean changed;
        do {
            budget.check(); changed = false;
            var schema = new HashMap<Key,Set<Term>>();
            for (var q : all) { budget.check(); if (Set.of(SUBCLASS,SUBPROPERTY,DOMAIN,RANGE).contains(q.predicate()))
                schema.computeIfAbsent(new Key(q.graph(),q.predicate(),q.subject()), k -> new HashSet<>()).add(q.object()); }
            for (var q : List.copyOf(all)) {
                budget.check(); var candidates = new ArrayList<Quad>();
                if (q.predicate().equals(SUBCLASS) || q.predicate().equals(SUBPROPERTY))
                    for (var target : schema.getOrDefault(new Key(q.graph(),q.predicate(),q.object()),Set.of()))
                        candidates.add(new Quad(q.graph(),q.subject(),q.predicate(),target));
                if (q.predicate().equals(TYPE)) for(var parent:schema.getOrDefault(new Key(q.graph(),SUBCLASS,q.object()),Set.of()))
                    candidates.add(new Quad(q.graph(),q.subject(),TYPE,parent));
                for(var parent:schema.getOrDefault(new Key(q.graph(),SUBPROPERTY,q.predicate()),Set.of())) if(parent instanceof Term.Iri predicate)
                    candidates.add(new Quad(q.graph(),q.subject(),predicate,q.object()));
                for(var domain:schema.getOrDefault(new Key(q.graph(),DOMAIN,q.predicate()),Set.of())) candidates.add(new Quad(q.graph(),q.subject(),TYPE,domain));
                if (!(q.object() instanceof Term.Literal)) for(var range:schema.getOrDefault(new Key(q.graph(),RANGE,q.predicate()),Set.of()))
                    candidates.add(new Quad(q.graph(),q.object(),TYPE,range));
                for(var inferred:candidates) { budget.check(); if(!all.contains(inferred)) {
                    bytes += charge(inferred);
                    if(all.size() >= maxQuads || bytes > budget.memoryBytes()) throw new RdfGraphStore.LimitExceeded("Inference size budget exceeded");
                    all.add(inferred); changed = true;
                }}
            }
        } while(changed);
        budget.check(); return Set.copyOf(all);
    }
    public static long charge(Quad quad) { return 768L + 4L * quad.toString().length(); }
}
