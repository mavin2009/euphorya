package io.euphorya.runtime;

import io.euphorya.algebra.RdfExpression;
import io.euphorya.model.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static io.euphorya.algebra.RdfExpression.Op.*;
import static org.junit.jupiter.api.Assertions.*;

class ScalarExpressionsTest {
    private static final QueryRow EMPTY=new QueryRow(Map.of());
    private static RdfExpression literal(String text,String type){
        return new RdfExpression.Constant(new Term.Literal(text,new Term.Iri("http://www.w3.org/2001/XMLSchema#"+type),Optional.empty()));
    }
    private static RdfExpression call(RdfExpression.Op op,RdfExpression...args){return new RdfExpression.Call(op,List.of(args));}
    @Test void invalidNumericAndBooleanLexicalsHaveFalseEffectiveBooleanValue(){
        // SPARQL 1.1 section 17.2.2: invalid lexical numeric/boolean EBV is false.
        // Tested normatively because the pinned reference evaluator raises an error here.
        for(String type:List.of("integer","decimal","float","double","boolean")){
            assertFalse(RdfExpressions.test(literal("bad",type),EMPTY));
            assertTrue(RdfExpressions.test(call(NOT,literal("bad",type)),EMPTY));
        }
    }
    @Test void nanNeverSatisfiesNumericRelationalOperators(){
        // Section 17.3 defines >= and <= as greater/less OR numeric equality, all false for NaN.
        for(var op:List.of(EQ,LT,LE,GT,GE)){
            assertFalse(RdfExpressions.test(call(op,literal("NaN","double"),literal("0","integer")),EMPTY));
            assertFalse(RdfExpressions.test(call(op,literal("0","integer"),literal("NaN","double")),EMPTY));
        }
        assertTrue(RdfExpressions.test(call(NE,literal("NaN","double"),literal("NaN","double")),EMPTY));
    }
    @Test void decodedSortKeysAreTransitiveAcrossPromotionTiesAndInvalidLexicals(){
        var keys=new ArrayList<io.euphorya.runtime.internal.expression.ScalarExpressions.OrderKey>();
        keys.add(io.euphorya.runtime.internal.expression.ScalarExpressions.orderKey(null));
        // Adjacent integers collapse to one floating value under numeric promotion. Boolean
        // lexical aliases and invalid lexical forms must not introduce inconsistent ties either.
        for(var pair:List.of(new String[]{"9007199254740992","integer"},new String[]{"9007199254740993","integer"},
                new String[]{"9007199254740992","double"},new String[]{"16777216","float"},new String[]{"16777217","integer"},
                new String[]{"0.1","decimal"},new String[]{"0.1","float"},new String[]{"0.1","double"},
                new String[]{"0","boolean"},new String[]{"1","boolean"},new String[]{"false","boolean"},new String[]{"true","boolean"},
                new String[]{"2","boolean"},new String[]{"NaN","double"},new String[]{"-INF","double"},new String[]{"INF","float"},
                new String[]{"bad","integer"},new String[]{"bad","string"},new String[]{"4.9E-324","double"}))
            keys.add(io.euphorya.runtime.internal.expression.ScalarExpressions.orderKey(((RdfExpression.Constant)literal(pair[0],pair[1])).value()));
        for(var a:keys)for(var b:keys){
            assertEquals(Integer.signum(a.compareTo(b)),-Integer.signum(b.compareTo(a)));
            for(var c:keys)if(a.compareTo(b)<=0&&b.compareTo(c)<=0)assertTrue(a.compareTo(c)<=0,"Sort ordering must be transitive");
        }
        var random=new Random(81731);var expected=new ArrayList<>(keys);expected.sort(Comparator.naturalOrder());
        for(int i=0;i<20;i++){
            Collections.shuffle(keys,random);keys.sort(Comparator.naturalOrder());
            for(int j=0;j<keys.size();j++)assertEquals(0,keys.get(j).compareTo(expected.get(j)));
        }
    }
    @Test void resourceFailuresAreNotSwallowedAsExpressionErrors(){
        var oversized=literal("1".repeat(65537),"integer");
        assertThrows(IllegalStateException.class,()->RdfExpressions.test(call(IS_NUMERIC,oversized),EMPTY));
        assertThrows(IllegalStateException.class,()->RdfExpressions.evaluate(call(COALESCE,call(ADD,oversized,literal("1","integer")),literal("0","integer")),EMPTY));
    }
}
