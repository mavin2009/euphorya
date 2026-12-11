package io.euphorya.integration.resolution;

import io.euphorya.algebra.*;
import io.euphorya.engine.EuphoryaEngine;
import io.euphorya.federation.resolution.*;
import io.euphorya.model.*;
import io.euphorya.rdf.memory.MemoryRdfDataset;
import io.euphorya.source.*;
import io.euphorya.source.resolution.*;
import io.euphorya.text.lucene.resolution.LuceneEntityCandidates;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.jupiter.api.Assertions.*;
import static io.euphorya.federation.resolution.ReconciliationResult.Status.*;

class EntityReconciliationIT {
    static final Term.Iri TYPE=iri("Organization"),CANONICAL=iri("canonical");
    static Term.Iri iri(String v){return new Term.Iri("urn:test:"+v);}
    static QueryBudget budget(){return new QueryBudget(64L<<20,0,Instant.now().plusSeconds(60),()->false);}
    static EntityReconciler reconciler(){return new EntityReconciler(ReconciliationPolicy.defaults(iri("new:")),(p,b)->new LuceneEntityCandidates(p,256L<<20,b));}
    static EntityProfile profile(String name,Map<String,String> ids,Map<String,String> context,Term.Iri existing){return new EntityProfile(TYPE,Set.of(name),ids,context,Optional.ofNullable(existing));}
    static Map<String,String> context(){return Map.of("website","example.invalid","location","North City");}
    static EntityMention mention(int id,String name,Map<String,String> ids,Map<String,String> context){return new EntityMention(iri("mention:"+id),iri("document"),"generation-1","row:"+id,List.of("recipient","parent recipient","provider").get(id%3),name,profile(name,ids,context,null));}
    static List<EntityMention> repeated(int count){var result=new ArrayList<EntityMention>();for(int i=0;i<count;i++)result.add(mention(i,List.of("Cardinal Health","Cardinal Health LLC","Cardinal Hlth").get(i%3),Map.of(),context()));return result;}

    @Test void emptyInputDoesNotBuildAnIndex(){
        var reconciler=new EntityReconciler(ReconciliationPolicy.defaults(iri("new:")),(p,b)->{throw new AssertionError("No index needed");});
        var result=reconciler.reconcile(List.of(),List.of(),budget());assertEquals(0,result.stats().lookups());assertTrue(result.entities().isEmpty());
    }
    @Test void thousandsOfVariantsUseOneExistingIdentityAndRemainQueryableInBothLanguages(){
        var reference=List.of(profile("Cardinal Health",Map.of(),context(),CANONICAL));
        var result=reconciler().reconcile(repeated(3000),reference,budget());
        assertEquals(1,result.entities().size());assertEquals(CANONICAL,result.entities().getFirst().id());
        assertEquals(3000,result.stats().linkedExisting());assertEquals(0,result.stats().review());
        assertEquals(4,result.stats().profiles());assertTrue(result.stats().lookups()<=8);assertTrue(result.stats().comparisons()<20);
        assertTrue(result.stats().retainedPeakBytes()<64L<<20);
        assertEquals(3000,result.decisions().stream().map(d->d.mention().id()).distinct().count());
        var quads=new ArrayList<Quad>();result.quads().forEach(quads::add);
        quads.add(Quad.triple(CANONICAL,iri("affiliatedWith"),iri("network")));
        var engine=new EuphoryaEngine(new MemoryRdfDataset("default",quads),new ReconciledPropertyGraph("resolved",result,budget()));
        try(var rows=engine.query(QueryRequest.sparql("SELECT DISTINCT ?entity ?network WHERE {?m <urn:euphorya:resolution:entity> ?entity . ?entity <urn:test:affiliatedWith> ?network}","urn:test:"),budget())){
            assertEquals(CANONICAL,rows.next().values().get("entity"));assertFalse(rows.hasNext());
        }
        try(var rows=engine.query(QueryRequest.cypher("MATCH (m:Mention)-[r:REFERS_TO]->(e:Entity) RETURN DISTINCT e.iri AS entity","resolved"),budget())){
            assertEquals(new GraphValue.Text(CANONICAL.value()),rows.next().values().get("entity"));assertFalse(rows.hasNext());
        }
        assertEquals(Set.of("recipient","parent recipient","provider"),result.decisions().stream().map(d->d.mention().role()).collect(java.util.stream.Collectors.toSet()));
        assertTrue(quads.stream().noneMatch(q->q.predicate().value().endsWith("sameAs")));
    }
    @Test void unknownVariantsCreateOneProvisionalIdentityIndependentOfInputOrderAndCanBeReused(){
        var input=repeated(1000);var first=reconciler().reconcile(input,List.of(),budget());
        assertEquals(1,first.entities().size());assertEquals(1,first.stats().newEntities());assertEquals(0,first.stats().review());
        var reverse=new ArrayList<>(input);Collections.reverse(reverse);
        assertEquals(first.entities().getFirst().id(),reconciler().reconcile(reverse,List.of(),budget()).entities().getFirst().id());
        var references=first.entities().stream().map(ReconciliationResult.Entity::evidence).toList();
        var later=reconciler().reconcile(List.of(mention(2000,"Cardinal Hlth",Map.of(),context())),references,budget());
        assertEquals(LINKED_EXISTING,later.decisions().getFirst().status());assertEquals(first.entities().getFirst().id(),later.entities().getFirst().id());
    }
    @Test void parentAndSubsidiaryStaySeparateWhenIdentifiersDiffer(){
        var refs=List.of(profile("Cardinal Health",Map.of("registration","PARENT"),context(),iri("parent")),
                profile("Cardinal Health LLC",Map.of("registration","SUBSIDIARY"),context(),iri("subsidiary")));
        var input=List.of(mention(1,"Cardinal Hlth",Map.of("registration","PARENT"),context()),mention(2,"Cardinal Health LLC",Map.of("registration","SUBSIDIARY"),context()));
        var result=reconciler().reconcile(input,refs,budget());assertEquals(2,result.entities().size());
        assertEquals(iri("parent"),result.decisions().get(0).entity().orElseThrow());assertEquals(iri("subsidiary"),result.decisions().get(1).entity().orElseThrow());
    }
    @Test void anAmbiguousBridgeQuarantinesTheWholeComponentInsteadOfPickingAnAnchor(){
        var refs=List.of(profile("Example Organization",Map.of("registration","A"),context(),iri("a")),profile("Example Organization",Map.of("registration","B"),context(),iri("b")));
        var mentions=List.of(mention(1,"Example Organization",Map.of(),context()),mention(2,"Example Organization",Map.of("registration","A"),context()));
        var result=reconciler().reconcile(mentions,refs,budget());
        assertTrue(result.entities().isEmpty());assertTrue(result.decisions().stream().allMatch(d->d.status()==REVIEW_CONFLICT&&d.entity().isEmpty()));
    }
    @Test void contradictoryIdentifiersCannotBecomeALearnedAlias(){
        var ref=profile("Example",Map.of("registration","A","tax","X"),context(),CANONICAL);
        var result=reconciler().reconcile(List.of(mention(1,"Example",Map.of("registration","A","tax","Y"),context())),List.of(ref),budget());
        assertEquals(REVIEW_CONFLICT,result.decisions().getFirst().status());assertTrue(result.entities().isEmpty());
    }
    @Test void nameAloneDoesNotCreateOrAssertAnIdentity(){
        var result=reconciler().reconcile(List.of(mention(1,"Example Company",Map.of(),Map.of()),mention(2,"EXAMPLE COMPANY",Map.of(),Map.of())),
                List.of(profile("Example Company",Map.of(),Map.of(),CANONICAL)),budget());
        assertTrue(result.entities().isEmpty());assertEquals(2,result.stats().review());
        assertTrue(result.decisions().stream().allMatch(d->d.status()==REVIEW_INSUFFICIENT));
        assertFalse(result.decisions().getFirst().candidates().isEmpty());
    }
    @Test void trustedIdentifierSurvivesContextDriftWithoutLearningTheDisputedValue(){
        var ref=profile("Example Company",Map.of("registry","001"),Map.of("city","Old City","website","example.invalid"),CANONICAL);
        var input=mention(1,"Example Co",Map.of("registry","001"),Map.of("city","New City","website","example.invalid"));
        var result=reconciler().reconcile(List.of(input),List.of(ref),budget());
        assertEquals(LINKED_EXISTING,result.decisions().getFirst().status());assertEquals(CANONICAL,result.entities().getFirst().id());
        assertFalse(result.entities().getFirst().evidence().context().containsKey("city"));
        assertEquals("New City",result.decisions().getFirst().mention().profile().context().get("city"));
        var audit=new ArrayList<Quad>();result.quads().forEach(audit::add);
        assertTrue(audit.stream().anyMatch(q->q.predicate().equals(ReconciliationResult.evidencePredicate("observed-context","city"))
                &&q.object() instanceof Term.Literal literal&&literal.lexical().equals("New City")));
    }
    @Test void unexplainedAcronymsWithCorroboratingContextBecomeReviewCandidatesNotDuplicateEntities(){
        var result=reconciler().reconcile(List.of(mention(1,"International Health Partners",Map.of(),context()),mention(2,"IHP",Map.of(),context())),List.of(),budget());
        assertTrue(result.entities().isEmpty());assertTrue(result.decisions().stream().allMatch(d->d.status()==REVIEW_INSUFFICIENT));
        assertTrue(result.decisions().stream().allMatch(d->!d.candidates().isEmpty()));
    }
    @Test void contextOnlyBridgesCannotHideConflictingContext(){
        var common=Map.of("website","example.invalid","phone","555-0100");
        var left=new HashMap<>(common);left.put("city","City A");var right=new HashMap<>(common);right.put("city","City B");
        var result=reconciler().reconcile(List.of(mention(1,"Example",Map.of(),left),mention(2,"Example",Map.of(),common),mention(3,"Example",Map.of(),right)),List.of(),budget());
        assertTrue(result.entities().isEmpty());assertTrue(result.decisions().stream().allMatch(d->d.status()==REVIEW_CONFLICT));
    }
    @Test void candidateOverflowCannotMasqueradeAsUniqueMatch(){
        var input=new ArrayList<EntityMention>();for(int i=0;i<20;i++)input.add(mention(i,"Example Company "+i,Map.of(),context()));
        var policy=new ReconciliationPolicy(iri("new:"),.72,2,1000,100,3);
        var result=new EntityReconciler(policy,(p,b)->new LuceneEntityCandidates(p,1L<<20,b)).reconcile(input,List.of(),budget());
        assertTrue(result.entities().isEmpty());assertTrue(result.decisions().stream().allMatch(d->d.status()==REVIEW_LIMIT));
    }
    @Test void budgetsAndCancellationFailBeforePublicationAndCloseTheIndex(){
        assertThrows(IllegalStateException.class,()->reconciler().reconcile(repeated(10),List.of(),new QueryBudget(1,0,Instant.now().plusSeconds(20),()->false)));
        var cancelled=new AtomicBoolean();var closed=new AtomicBoolean();var limits=new QueryBudget(1L<<20,0,Instant.now().plusSeconds(20),cancelled::get);
        var reconciler=new EntityReconciler(ReconciliationPolicy.defaults(iri("new:")),(profiles,b)->new EntityCandidateIndex(){
            public Candidates find(EntityProfile profile,boolean ids,int limit,QueryBudget budget){cancelled.set(true);return new Candidates(List.of(0),true);}
            public void close(){closed.set(true);}
        });
        assertThrows(IllegalStateException.class,()->reconciler.reconcile(repeated(2),List.of(),limits));assertTrue(closed.get());
        var m=mention(1,"Example",Map.of("id","001"),context());
        assertThrows(IllegalArgumentException.class,()->reconciler().reconcile(List.of(m,m),List.of(),budget()));
    }
    @Test void identifierNamespacesAndCaseRemainSignificant(){
        var mentions=List.of(mention(1,"Example",Map.of("registry-A","001"),Map.of()),mention(2,"Example",Map.of("registry-B","001"),Map.of()),mention(3,"Example",Map.of("registry-A","abc"),Map.of()),mention(4,"Example",Map.of("registry-A","ABC"),Map.of()));
        var result=reconciler().reconcile(mentions,List.of(),budget());
        // Shared spelling alone is insufficient evidence, even though each input carries an identifier.
        assertTrue(result.decisions().stream().noneMatch(d->d.entity().isPresent()&&result.decisions().stream().filter(x->x.entity().equals(d.entity())).count()>1));
    }
}
