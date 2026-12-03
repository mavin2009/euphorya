package io.euphorya.conformance.sparql;
import io.euphorya.conformance.support.RdfOracle;

import io.euphorya.model.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ResultBagTest {
    static RdfOracle.Results rows(QueryRow... rows){return new RdfOracle.Results(List.of("v"),List.of(rows));}
    static QueryRow row(Term value){return new QueryRow(Map.of("v",value));}
    @Test void oraclePreservesBagsUnboundAndBlankNodeIdentityAcrossRows(){
        var a=row(new Term.BlankNode("a","one"));var b=row(new Term.BlankNode("b","one"));var c=row(new Term.BlankNode("b","two"));
        RdfOracle.assertBag(rows(a,a),rows(b,b));
        assertThrows(AssertionError.class,()->RdfOracle.assertBag(rows(a,a),rows(b,c)));
        assertThrows(AssertionError.class,()->RdfOracle.assertBag(rows(a,a),rows(b)));
        assertThrows(AssertionError.class,()->RdfOracle.assertBag(rows(new QueryRow(Map.of())),rows(b)));
    }
    @Test void oracleUsesLexicalTermEqualityNotNumericValueEquality(){
        var type=new Term.Iri("http://www.w3.org/2001/XMLSchema#integer");
        assertThrows(AssertionError.class,()->RdfOracle.assertBag(rows(row(new Term.Literal("01",type,Optional.empty()))),rows(row(new Term.Literal("1",type,Optional.empty())))));
    }
}
