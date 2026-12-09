package io.euphorya.cluster;

import io.euphorya.cluster.internal.protocol.*;
import io.euphorya.model.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MutationCodecTest {
    @Test void blankIdentitiesSurviveRetriesWithoutCollapsingDistinctNodes(){
        var predicate=new Term.Iri("urn:p");
        var a=new Term.BlankNode("random-scope-a","random-label-a");var b=new Term.BlankNode("random-scope-b","random-label-b");
        var againA=new Term.BlankNode("other-a","other-label-a");var againB=new Term.BlankNode("other-b","other-label-b");
        byte[] first=MutationCodec.encode("request",List.of(RdfChange.add(List.of(Quad.triple(a,predicate,b),Quad.triple(b,predicate,a)))),4096);
        byte[] second=MutationCodec.encode("request",List.of(RdfChange.add(List.of(Quad.triple(againA,predicate,againB),Quad.triple(againB,predicate,againA)))),4096);
        assertArrayEquals(first,second);
        var quads=MutationCodec.decode(first,4096).changes().getFirst().quads();
        assertNotEquals(quads.getFirst().subject(),quads.getFirst().object());
        assertEquals(quads.getFirst().subject(),quads.getLast().object());
        assertNotEquals(MutationCodec.decode(first,4096).changes(),MutationCodec.decode(MutationCodec.encode("another",List.of(RdfChange.add(quads)),4096),4096).changes());
    }
    @Test void rejectsTruncationTrailingBytesAndAllocationBombs(){
        byte[] valid=MutationCodec.encode("a",List.of(RdfChange.add(List.of())),4096);
        for(int i=0;i<valid.length;i++){byte[] truncated=Arrays.copyOf(valid,i);assertThrows(IllegalArgumentException.class,()->MutationCodec.decode(truncated,4096));}
        assertThrows(IllegalArgumentException.class,()->MutationCodec.decode(Arrays.copyOf(valid,valid.length+1),4096));
        byte[] bomb=valid.clone();Arrays.fill(bomb,4,8,(byte)0x7f);
        assertThrows(IllegalArgumentException.class,()->MutationCodec.decode(bomb,4096));
        assertThrows(IllegalArgumentException.class,()->MutationCodec.encode("\n",List.of(),4096));
        var large=RdfChange.add(List.of(Quad.triple(new Term.Iri("urn:"+"x".repeat(5000)),new Term.Iri("urn:p"),new Term.Iri("urn:o"))));
        assertThrows(IllegalArgumentException.class,()->MutationCodec.encode("a",List.of(large),1024));
    }
    @Test void receiptIsImmutableAndRoundTrips(){
        byte[] digest=new byte[32];var receipt=new Receipt(200,true,7,12,digest);digest[0]=4;
        assertEquals(0,receipt.digest()[0]);assertTrue(receipt.matches(new byte[32]));
        var copy=Receipt.decode(receipt.encode());assertEquals(12,copy.index());assertEquals(7,copy.revision());assertTrue(copy.graphExisted());
        assertThrows(IllegalStateException.class,()->Receipt.decode(new byte[100]));
    }
}
