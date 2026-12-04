package io.euphorya.rdf.store;

import io.euphorya.model.*;
import io.euphorya.source.*;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class OwlRlTest {
    static Term.Iri iri(String s){return new Term.Iri(s);}
    static Term.Iri owl(String s){return iri("http://www.w3.org/2002/07/owl#"+s);}
    static final Term.Iri TYPE=iri("http://www.w3.org/1999/02/22-rdf-syntax-ns#type");
    static QueryBudget budget(){return new QueryBudget(8L<<20,0,Instant.now().plusSeconds(30),()->false);}
    static Quad q(String s,Term.Iri p,String o){return Quad.triple(iri("urn:"+s),p,iri("urn:"+o));}
    static NativeRdfStore store(List<Quad> input){
        var store=new NativeRdfStore(null,10000,budget(),InferenceProfile.OWL2_RL_CORE);
        store.apply(List.of(RdfChange.add(input)),budget());return store;
    }
    @Test void inverseSymmetricTransitivePropertiesReachFixedPoint(){
        var p=iri("urn:p");var inverse=iri("urn:inverse");
        try(var store=store(List.of(Quad.triple(p,TYPE,owl("TransitiveProperty")),
                Quad.triple(p,TYPE,owl("SymmetricProperty")),Quad.triple(p,owl("inverseOf"),inverse),
                q("a",p,"b"),q("b",p,"c")))){
            var inferred=store.snapshot(true,budget()).quads();
            assertTrue(inferred.contains(q("a",p,"c")));assertTrue(inferred.contains(q("c",p,"a")));
            assertTrue(inferred.contains(q("c",inverse,"a")));
            assertEquals(5,store.snapshot(false,budget()).quads().size());
            assertEquals(Set.copyOf(inferred),Set.copyOf(store.snapshot(true,budget()).quads()));
        }
    }
    @Test void equivalentClassesAndPropertiesPropagateTypesAndValues(){
        try(var store=store(List.of(q("A",owl("equivalentClass"),"B"),q("p",owl("equivalentProperty"),"q"),
                q("a",TYPE,"A"),q("a",iri("urn:p"),"b")))){
            var result=store.snapshot(true,budget()).quads();
            assertTrue(result.contains(q("a",TYPE,"B")));assertTrue(result.contains(q("a",iri("urn:q"),"b")));
        }
    }
    @Test void equalityReplacesSubjectPredicateAndObjectAndHonorsDeletion(){
        var equality=q("a",owl("sameAs"),"b");
        try(var store=store(List.of(equality,q("p",owl("sameAs"),"q"),q("a",iri("urn:p"),"a")))){
            assertTrue(store.snapshot(true,budget()).quads().contains(q("b",iri("urn:q"),"b")));
            store.apply(List.of(RdfChange.remove(List.of(equality))),budget());
            assertFalse(store.snapshot(true,budget()).quads().contains(q("b",iri("urn:q"),"b")));
        }
    }
    @Test void functionalAndInverseFunctionalPropertiesDeriveEquality(){
        var p=iri("urn:p");
        for(String kind:List.of("FunctionalProperty","InverseFunctionalProperty")){
            boolean inverse=kind.startsWith("Inverse");
            try(var store=store(List.of(Quad.triple(p,TYPE,owl(kind)),
                    inverse?q("a",p,"x"):q("x",p,"a"),inverse?q("b",p,"x"):q("x",p,"b")))){
                assertTrue(store.snapshot(true,budget()).quads().contains(q("a",owl("sameAs"),"b")));
            }
        }
    }
    @Test void namedGraphsNeverShareSchemaOrEquality(){
        var g=Optional.<Term>of(iri("urn:g"));var p=iri("urn:p");
        try(var store=store(List.of(Quad.triple(p,TYPE,owl("SymmetricProperty")),
                new Quad(g,iri("urn:a"),p,iri("urn:b"))))){
            assertFalse(store.snapshot(true,budget()).quads().contains(new Quad(g,iri("urn:b"),p,iri("urn:a"))));
        }
    }
    @Test void contradictionsFailWithoutChangingAssertedData(){
        var p=iri("urn:p");
        var cases=List.of(
                List.of(q("a",owl("sameAs"),"b"),q("a",owl("differentFrom"),"b")),
                List.of(q("A",owl("disjointWith"),"B"),q("a",TYPE,"A"),q("a",TYPE,"B")),
                List.of(Quad.triple(p,TYPE,owl("IrreflexiveProperty")),q("a",p,"a")),
                List.of(Quad.triple(p,TYPE,owl("AsymmetricProperty")),q("a",p,"b"),q("b",p,"a")),
                List.of(q("p",owl("propertyDisjointWith"),"q"),q("a",p,"b"),q("a",iri("urn:q"),"b")),
                List.of(Quad.triple(iri("urn:a"),TYPE,owl("Nothing"))));
        for(var input:cases)try(var store=store(input)){
            assertThrows(RdfGraphStore.InconsistentOntology.class,()->store.snapshot(true,budget()));
            assertEquals(Set.copyOf(input),Set.copyOf(store.snapshot(false,budget()).quads()));
        }
    }
    @Test void unsupportedAxiomsNeverReturnASilentlyIncompleteInferredAnswer(){
        for(String construct:List.of("intersectionOf","propertyChainAxiom","hasKey","someValuesFrom"))
            try(var store=store(List.of(q("A",owl(construct),"B")))){
                assertThrows(UnsupportedOperationException.class,()->store.snapshot(true,budget()));
            }
        assertThrows(IllegalArgumentException.class,()->InferenceProfile.parse("owl2-rl"));
    }
    @Test void inferenceHonorsCountMemoryAndCancellation(){
        var input=List.of(q("a",iri("urn:p"),"b"));
        try(var store=new NativeRdfStore(null,1,budget(),InferenceProfile.OWL2_RL_CORE)){
            store.apply(List.of(RdfChange.add(input)),budget());
            assertThrows(RdfGraphStore.LimitExceeded.class,()->store.snapshot(true,budget()));
            assertEquals(input,store.snapshot(false,budget()).quads());
        }
        try(var store=store(input)){
            assertThrows(IllegalStateException.class,()->store.snapshot(true,new QueryBudget(8L<<20,0,Instant.now().plusSeconds(30),()->true)));
            assertThrows(RdfGraphStore.LimitExceeded.class,()->store.snapshot(true,new QueryBudget(2000,0,Instant.now().plusSeconds(30),()->false)));
        }
    }
}
