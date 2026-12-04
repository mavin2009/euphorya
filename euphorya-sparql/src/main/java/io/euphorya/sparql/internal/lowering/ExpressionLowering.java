package io.euphorya.sparql.internal.lowering;

import io.euphorya.algebra.RdfExpression;
import io.euphorya.model.Term;
import org.eclipse.rdf4j.query.algebra.*;
import org.eclipse.rdf4j.model.*;
import java.util.*;
import static io.euphorya.algebra.RdfExpression.Op.*;

/** Syntax adapter only; runtime owns RDF value comparison and expression errors. */
final class ExpressionLowering {
    RdfExpression lower(ValueExpr expression){return lower(expression,0);}
    private RdfExpression lower(ValueExpr expression,int depth){
        if(depth>128)throw new IllegalArgumentException("Expression nesting exceeds 128");
        java.util.function.Function<ValueExpr,RdfExpression> child=e->lower(e,depth+1);
        return switch(expression){
            case Var v -> v.hasValue()?constant(v.getValue()):new RdfExpression.Variable(v.getName());
            case ValueConstant c -> constant(c.getValue());
            case And a -> call(AND,child.apply(a.getLeftArg()),child.apply(a.getRightArg()));
            case Or o -> call(OR,child.apply(o.getLeftArg()),child.apply(o.getRightArg()));
            case Not n -> call(NOT,child.apply(n.getArg()));
            case Compare c -> call(switch(c.getOperator()){case EQ->EQ;case NE->NE;case LT->LT;case LE->LE;case GT->GT;case GE->GE;},child.apply(c.getLeftArg()),child.apply(c.getRightArg()));
            case SameTerm s -> call(SAME_TERM,child.apply(s.getLeftArg()),child.apply(s.getRightArg()));
            case MathExpr m -> call(switch(m.getOperator()){case PLUS->ADD;case MINUS->SUBTRACT;case MULTIPLY->MULTIPLY;case DIVIDE->DIVIDE;},child.apply(m.getLeftArg()),child.apply(m.getRightArg()));
            case Bound b -> call(BOUND,child.apply(b.getArg()));
            case If i -> call(IF,child.apply(i.getCondition()),child.apply(i.getResult()),child.apply(i.getAlternative()));
            case Coalesce c -> new RdfExpression.Call(COALESCE,c.getArguments().stream().map(child).toList());
            case ListMemberOperator m -> new RdfExpression.Call(IN,m.getArguments().stream().map(child).toList());
            case IsURI i -> call(IS_IRI,child.apply(i.getArg()));
            case IsBNode i -> call(IS_BLANK,child.apply(i.getArg()));
            case IsLiteral i -> call(IS_LITERAL,child.apply(i.getArg()));
            case IsNumeric i -> call(IS_NUMERIC,child.apply(i.getArg()));
            case Str s -> call(STR,child.apply(s.getArg()));
            case Lang l -> call(LANG,child.apply(l.getArg()));
            case Datatype d -> call(DATATYPE,child.apply(d.getArg()));
            case LangMatches l -> call(LANG_MATCHES,child.apply(l.getLeftArg()),child.apply(l.getRightArg()));
            case FunctionCall f -> new RdfExpression.Call(function(f.getURI()),f.getArgs().stream().map(child).toList());
            default -> throw new UnsupportedOperationException("Unsupported SPARQL expression: "+expression.getClass().getSimpleName());
        };
    }
    private static RdfExpression.Op function(String iri){
        return switch(iri){
            case "http://www.w3.org/2005/xpath-functions#string-length" -> STRLEN;
            case "http://www.w3.org/2005/xpath-functions#upper-case" -> UCASE;
            case "http://www.w3.org/2005/xpath-functions#lower-case" -> LCASE;
            case "http://www.w3.org/2005/xpath-functions#contains" -> CONTAINS;
            case "http://www.w3.org/2005/xpath-functions#starts-with" -> STARTS;
            case "http://www.w3.org/2005/xpath-functions#ends-with" -> ENDS;
            case "http://www.w3.org/2005/xpath-functions#concat" -> CONCAT;
            default -> throw new UnsupportedOperationException("Unsupported SPARQL function: "+iri);
        };
    }
    private static RdfExpression call(RdfExpression.Op op,RdfExpression...args){return new RdfExpression.Call(op,List.of(args));}
    private static RdfExpression constant(Value value){
        Term term=switch(value){
            case IRI i -> new Term.Iri(i.stringValue());
            case Literal l -> new Term.Literal(l.getLabel(),new Term.Iri(l.getDatatype().stringValue()),l.getLanguage());
            default -> throw new UnsupportedOperationException("Unsupported expression constant");
        };
        return new RdfExpression.Constant(term);
    }
}
