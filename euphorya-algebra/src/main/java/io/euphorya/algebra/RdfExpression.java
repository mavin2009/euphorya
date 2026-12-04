package io.euphorya.algebra;

import io.euphorya.model.Term;
import java.util.*;

/** Owned, deterministic SPARQL scalar expressions; no evaluator-specific objects cross this boundary. */
public sealed interface RdfExpression {
    record Variable(String name) implements RdfExpression {public Variable {Objects.requireNonNull(name);}}
    record Constant(Term value) implements RdfExpression {public Constant {Objects.requireNonNull(value);}}
    enum Op {
        AND, OR, NOT, EQ, NE, LT, LE, GT, GE, SAME_TERM, ADD, SUBTRACT, MULTIPLY, DIVIDE,
        BOUND, IF, COALESCE, IN, IS_IRI, IS_BLANK, IS_LITERAL, IS_NUMERIC,
        STR, LANG, DATATYPE, STRLEN, UCASE, LCASE, CONTAINS, STARTS, ENDS, LANG_MATCHES, CONCAT
    }
    record Call(Op op,List<RdfExpression> arguments) implements RdfExpression {
        public Call {
            Objects.requireNonNull(op);arguments=List.copyOf(arguments);
            int size=arguments.size();
            boolean valid=switch(op) {
                case IF -> size==3;
                case IN -> size>=1;
                case COALESCE,CONCAT -> true;
                case NOT,BOUND,IS_IRI,IS_BLANK,IS_LITERAL,IS_NUMERIC,STR,LANG,DATATYPE,STRLEN,UCASE,LCASE -> size==1;
                default -> size==2;
            };
            if(!valid)throw new IllegalArgumentException("Invalid expression arity: "+op);
        }
    }
    default Set<String> variables() {
        var result=new HashSet<String>();var pending=new ArrayDeque<RdfExpression>();pending.push(this);
        while(!pending.isEmpty())switch(pending.pop()){
            case Variable v -> result.add(v.name());
            case Constant ignored -> {}
            case Call c -> c.arguments().forEach(pending::push);
        }
        return Set.copyOf(result);
    }
}
