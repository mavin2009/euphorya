package io.euphorya.text.lucene.resolution;

import io.euphorya.model.Term;
import io.euphorya.source.*;
import io.euphorya.source.resolution.*;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class LuceneEntityCandidatesTest {
    static QueryBudget budget(){return new QueryBudget(8L<<20,0,Instant.now().plusSeconds(30),()->false);}
    static EntityProfile profile(String type,String name,Map<String,String> ids){return new EntityProfile(new Term.Iri("urn:"+type),Set.of(name),ids,Map.of(),Optional.empty());}
    @Test void fuzzyExpansionDoesNotSilentlyDropCandidatesAtTheDefaultTopTermsLimit(){
        var profiles=new ArrayList<EntityProfile>();for(int i=0;i<100;i++)profiles.add(profile("Org",String.format(Locale.ROOT,"keya%02d",i),Map.of()));
        try(var index=new LuceneEntityCandidates(profiles,4L<<20,budget())){
            var all=index.find(profiles.getFirst(),false,128,budget());assertTrue(all.complete());assertEquals(100,all.profiles().size());
            var truncated=index.find(profiles.getFirst(),false,10,budget());assertFalse(truncated.complete());assertEquals(10,truncated.profiles().size());
        }
    }
    @Test void identifierBlocksRespectTypeSchemeCaseAndLeadingZeros(){
        var profiles=List.of(profile("Org","A",Map.of("registry","001")),profile("Org","B",Map.of("registry","1")),profile("Org","C",Map.of("other-registry","001")),
                profile("Person","D",Map.of("registry","001")),profile("Org","E",Map.of("registry","ABC")),profile("Org","F",Map.of("registry","abc")));
        try(var index=new LuceneEntityCandidates(profiles,1L<<20,budget())){
            for(int i=0;i<profiles.size();i++)assertEquals(List.of(i),index.find(profiles.get(i),true,16,budget()).profiles());
        }
    }
    @Test void diskAdmissionCancellationAndClosedUseFailExplicitly(){
        var profiles=List.of(profile("Org","Example",Map.of()));
        assertThrows(IllegalStateException.class,()->new LuceneEntityCandidates(profiles,1,budget()));
        assertThrows(IllegalStateException.class,()->new LuceneEntityCandidates(profiles,1L<<20,new QueryBudget(1L<<20,0,Instant.now().plusSeconds(20),()->true)));
        var index=new LuceneEntityCandidates(profiles,1L<<20,budget());index.close();index.close();
        assertThrows(IllegalStateException.class,()->index.find(profiles.getFirst(),false,16,budget()));
    }
}
