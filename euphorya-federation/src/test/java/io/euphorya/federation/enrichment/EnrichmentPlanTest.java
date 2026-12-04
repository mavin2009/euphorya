package io.euphorya.federation.enrichment;

import io.euphorya.model.Term;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class EnrichmentPlanTest {
    @Test void customVocabularyAndNamedReferenceGraphAreConfigurable() {
        var properties=new Properties();
        properties.setProperty("column","municipality");
        properties.setProperty("entity.type","urn:Municipality");
        properties.setProperty("projection.column","province");
        properties.setProperty("projection.relation","urn:within");
        properties.setProperty("projection.type","urn:Province");
        properties.setProperty("reference.graph","urn:reference");
        properties.setProperty("constraint.predicate","urn:country");
        properties.setProperty("constraint.iri","urn:Canada");
        properties.setProperty("language","FR");
        properties.setProperty("cache-bytes","0");
        var plan=EnrichmentPlan.from(properties);
        assertEquals("municipality",plan.column());assertEquals("fr",plan.language());
        assertEquals(Optional.of(new Term.Iri("urn:reference")),plan.referenceGraph());
        assertEquals(Map.of(new Term.Iri("urn:country"),new Term.Iri("urn:Canada")),plan.constraints());
        assertEquals("province",plan.projections().getFirst().column());assertEquals(0,plan.cacheBytes());
    }

    @Test void namedDeclarationsSupportIndependentEvidenceAndEntityOnlyResolution() {
        var p=new Properties();p.setProperty("entity.type","urn:Organization");p.setProperty("column","name");
        p.setProperty("projections","");p.setProperty("contexts","registry,country");
        p.setProperty("context.registry.column","registry_id");p.setProperty("context.registry.predicate","urn:code");
        p.setProperty("context.registry.match","exact");p.setProperty("context.registry.required","false");
        p.setProperty("context.country.column","country");p.setProperty("context.country.predicate","urn:country");
        p.setProperty("constraints","active,sector");
        p.setProperty("constraint.active.predicate","urn:status");p.setProperty("constraint.active.iri","urn:Active");
        p.setProperty("constraint.sector.predicate","urn:sector");p.setProperty("constraint.sector.iri","urn:Public");
        var plan=EnrichmentPlan.from(p);assertTrue(plan.projections().isEmpty());assertEquals(2,plan.constraints().size());
        assertEquals("@self",plan.contexts().getFirst().projection());assertFalse(plan.contexts().getFirst().required());
        assertEquals(EnrichmentPlan.Matching.EXACT,plan.contexts().getFirst().matching());
        assertTrue(plan.contexts().get(1).required());
        p.setProperty("projections","region,parent");
        for(String id:List.of("region","parent")){
            p.setProperty("projection."+id+".relation","urn:"+id);p.setProperty("projection."+id+".type","urn:Group");
        }
        p.setProperty("context.registry.projection","@self");p.setProperty("context.country.projection","region");
        assertEquals(2,EnrichmentPlan.from(p).projections().size());
    }
    @Test void conflictingNamedDeclarationsAndUnsafeContextSettingsFailClosed() {
        for(var setting:List.of(Map.entry("contexts","a,a"),Map.entry("context.match","approximate"),
                Map.entry("context.required","yes"),Map.entry("context.projection","missing"),
                Map.entry("context.unknown","x"),Map.entry("projections","a,,b"),
                Map.entry("contexts","too.many.parts"))) {
            var p=new Properties();p.setProperty("profile","wikidata-us-cities");p.setProperty("context.column","region");
            p.setProperty(setting.getKey(),setting.getValue());assertThrows(IllegalArgumentException.class,()->EnrichmentPlan.from(p),setting.toString());
        }
        var p=new Properties();p.setProperty("profile","wikidata-us-cities");p.setProperty("projections","");
        p.setProperty("projection.column","orphan");assertThrows(IllegalArgumentException.class,()->EnrichmentPlan.from(p));
    }

    @Test void malformedSettingsFailInsteadOfSilentlyChangingResolution() {
        for(var setting:List.of(Map.entry("profile","unknown"),Map.entry("cache-byte","0"),
                Map.entry("cache-bytes","-1"),Map.entry("cache-bytes","67108865"),Map.entry("max-visited","0"),
                Map.entry("projection.depth","33"),Map.entry("type.depth","0"),Map.entry("language","en_US"),
                Map.entry("labels","urn:label,urn:label"),Map.entry("projection.column","city_entity"),
                Map.entry("constraint.predicate","urn:country"))) {
            var properties=new Properties();properties.setProperty("profile","wikidata-us-cities");
            properties.setProperty(setting.getKey(),setting.getValue());
            assertThrows(IllegalArgumentException.class,()->EnrichmentPlan.from(properties),setting.toString());
        }
        assertThrows(IllegalArgumentException.class,()->EnrichmentPlan.from(new Properties()));
    }
}
