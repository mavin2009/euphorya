package io.euphorya.federation.resolution;

import io.euphorya.model.*;
import io.euphorya.source.resolution.*;
import java.util.*;
import java.util.stream.Stream;

/** Detached, bounded staging result. It performs no graph writes and never emits owl:sameAs.
 * Persist accepted canonical entities as reference evidence before reconciling a later batch.
 */
public record ReconciliationResult(String policy, List<Entity> entities, List<Decision> decisions, Stats stats) {
    public enum Status { LINKED_EXISTING, NEW_ENTITY, REVIEW_INSUFFICIENT, REVIEW_CONFLICT, REVIEW_LIMIT }
    public record Entity(Term.Iri id, EntityProfile evidence) {}
    public record Candidate(String profile, Optional<Term.Iri> existingEntity, double nameSimilarity,
                            Set<String> identifiers, Set<String> context, Set<String> conflicts, boolean supportsLink) {
        public Candidate {identifiers=Set.copyOf(identifiers);context=Set.copyOf(context);conflicts=Set.copyOf(conflicts);}
    }
    public record Decision(EntityMention mention, Status status, Optional<Term.Iri> entity, List<Candidate> candidates) {
        public Decision {entity=Objects.requireNonNull(entity);candidates=List.copyOf(candidates);}
    }
    public record Stats(long mentions, long profiles, long lookups, long comparisons, long linkedExisting,
                        long newEntities, long review, long retainedPeakBytes) {}
    public ReconciliationResult {entities=List.copyOf(entities);decisions=List.copyOf(decisions);}
    public static Term.Iri predicate(String local){return new Term.Iri("urn:euphorya:resolution:"+local);}
    public static Term.Iri evidencePredicate(String kind,String key){return predicate(kind+"/"+java.net.URLEncoder.encode(key,java.nio.charset.StandardCharsets.UTF_8));}
    private static final Term.Iri TYPE=new Term.Iri("http://www.w3.org/1999/02/22-rdf-syntax-ns#type");
    private static Term.Literal text(String value){return new Term.Literal(value,new Term.Iri("http://www.w3.org/2001/XMLSchema#string"),Optional.empty());}
    /** Source mentions remain distinct provenance records; only accepted identity links join entities. */
    public Iterable<Quad> quads() {
        return () -> Stream.concat(entities.stream().flatMap(e -> {
            var rows=new ArrayList<Quad>();rows.add(Quad.triple(e.id(),TYPE,e.evidence().type()));
            e.evidence().names().forEach(n -> rows.add(Quad.triple(e.id(),new Term.Iri("http://www.w3.org/2004/02/skos/core#altLabel"),text(n))));
            e.evidence().identifiers().forEach((k,v)->rows.add(Quad.triple(e.id(),evidencePredicate("identifier",k),text(v))));
            e.evidence().context().forEach((k,v)->rows.add(Quad.triple(e.id(),evidencePredicate("context",k),text(v))));
            return rows.stream();
        }),decisions.stream().flatMap(d -> {
            var m=d.mention();var rows=new ArrayList<Quad>();
            rows.add(Quad.triple(m.id(),TYPE,predicate("Mention")));
            rows.add(Quad.triple(m.id(),new Term.Iri("http://www.w3.org/ns/prov#wasDerivedFrom"),m.source()));
            for(var e:Map.of("generation",m.generation(),"location",m.location(),"role",m.role(),"text",m.text(),"status",d.status().name(),"policy",policy).entrySet())
                rows.add(Quad.triple(m.id(),predicate(e.getKey()),text(e.getValue())));
            m.profile().identifiers().forEach((k,v)->rows.add(Quad.triple(m.id(),evidencePredicate("observed-identifier",k),text(v))));
            m.profile().context().forEach((k,v)->rows.add(Quad.triple(m.id(),evidencePredicate("observed-context",k),text(v))));
            rows.add(Quad.triple(m.id(),predicate("profile"),text(EntityReconciler.fingerprint(m.profile()))));
            d.entity().ifPresent(id -> rows.add(Quad.triple(m.id(),predicate("entity"),id)));
            // Candidate explanations remain available even when no canonical entity is assigned.
            for(var c:d.candidates()) {
                String evidence=c.profile()+" existing="+c.existingEntity().map(Term.Iri::value).orElse("")+" score="+c.nameSimilarity()+" identifiers="+new TreeSet<>(c.identifiers())
                        +" context="+new TreeSet<>(c.context())+" conflicts="+new TreeSet<>(c.conflicts())+" supportsLink="+c.supportsLink();
                rows.add(Quad.triple(m.id(),predicate("evidence"),text(evidence)));
            }
            return rows.stream();
        })).iterator();
    }
}
