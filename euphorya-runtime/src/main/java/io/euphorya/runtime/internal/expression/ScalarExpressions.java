package io.euphorya.runtime.internal.expression;

import io.euphorya.algebra.RdfExpression;
import io.euphorya.model.*;
import java.math.*;
import java.util.*;
import static io.euphorya.algebra.RdfExpression.Op.*;

/** SPARQL expression errors are distinct from resource/cancellation failures. */
public final class ScalarExpressions {
    private static final int MAX_SCALAR=65536;
    private static final java.util.regex.Pattern INTEGER=java.util.regex.Pattern.compile("[+-]?[0-9]+");
    private static final java.util.regex.Pattern DECIMAL=java.util.regex.Pattern.compile("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)");
    private static final java.util.regex.Pattern FLOATING=java.util.regex.Pattern.compile("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?");
    private static final String XSD="http://www.w3.org/2001/XMLSchema#";
    private static final Set<String> INTEGERS=Set.of("integer","long","int","short","byte","nonNegativeInteger",
            "positiveInteger","nonPositiveInteger","negativeInteger","unsignedLong","unsignedInt","unsignedShort","unsignedByte");
    public static final class EvaluationError extends RuntimeException {
        private EvaluationError(){super("SPARQL expression error",null,false,false);}
    }
    private static final EvaluationError ERROR=new EvaluationError();
    private ScalarExpressions(){}
    public static boolean test(RdfExpression expression,QueryRow row){
        try{return ebv(value(expression,row));}catch(EvaluationError ignored){return false;}
    }
    public static Optional<Term> optional(RdfExpression expression,QueryRow row){
        try{return Optional.of(value(expression,row));}catch(EvaluationError ignored){return Optional.empty();}
    }
    public static Term value(RdfExpression expression,QueryRow row){
        return switch(expression){
            case RdfExpression.Variable v -> {
                var result=row.values().get(v.name());if(!(result instanceof Term term))throw ERROR;yield term;
            }
            case RdfExpression.Constant c -> c.value();
            case RdfExpression.Call c -> call(c,row);
        };
    }
    private static Term call(RdfExpression.Call call,QueryRow row){
        var args=call.arguments();var op=call.op();
        if(op==BOUND)return bool(optional(args.getFirst(),row).isPresent());
        if(op==IF)return value(args.get(ebv(value(args.getFirst(),row))?1:2),row);
        if(op==COALESCE){
            for(var arg:args){var result=optional(arg,row);if(result.isPresent())return result.get();}throw ERROR;
        }
        if(op==AND||op==OR){
            Boolean left=null;try{left=ebv(value(args.getFirst(),row));}catch(EvaluationError ignored){}
            if(left!=null&&(op==AND&&!left||op==OR&&left))return bool(left);
            Boolean right=null;try{right=ebv(value(args.get(1),row));}catch(EvaluationError ignored){}
            if(right!=null&&(op==AND&&!right||op==OR&&right))return bool(right);
            if(left==null||right==null)throw ERROR;
            return bool(op==AND?left&&right:left||right);
        }
        if(op==IN){
            if(args.size()==1)return bool(false);
            var left=value(args.getFirst(),row);boolean error=false;
            for(int i=1;i<args.size();i++)try{if(equal(left,value(args.get(i),row)))return bool(true);}catch(EvaluationError ignored){error=true;}
            if(error)throw ERROR;return bool(false);
        }
        if(op==CONCAT){
            var text=new StringBuilder();String language=null;boolean sameLanguage=true;
            for(int i=0;i<args.size();i++){
                var literal=string(value(args.get(i),row));if(literal.lexical().length()>MAX_SCALAR-text.length())throw new IllegalStateException("Expression scalar limit exceeded");text.append(literal.lexical());
                String current=literal.language().orElse(null);
                if(i==0)language=current;else if(!Objects.equals(language,current))sameLanguage=false;
            }
            return text(text.toString(),sameLanguage?language:null);
        }
        Term first=value(args.getFirst(),row);
        return switch(op){
            case NOT -> bool(!ebv(first));
            case IS_IRI -> bool(first instanceof Term.Iri);
            case IS_BLANK -> bool(first instanceof Term.BlankNode);
            case IS_LITERAL -> bool(first instanceof Term.Literal);
            case IS_NUMERIC -> {boolean valid=false;try{number(first);valid=true;}catch(EvaluationError ignored){}yield bool(valid);}
            case STR -> {
                if(first instanceof Term.Iri iri)yield text(iri.value(),null);
                if(first instanceof Term.Literal literal)yield text(literal.lexical(),null);throw ERROR;
            }
            case LANG -> {if(!(first instanceof Term.Literal literal))throw ERROR;yield text(literal.language().orElse(""),null);}
            case DATATYPE -> {if(!(first instanceof Term.Literal literal))throw ERROR;yield literal.datatype();}
            case STRLEN -> integer(string(first).lexical().codePointCount(0,string(first).lexical().length()));
            case UCASE,LCASE -> {var literal=string(first);yield text(op==UCASE?literal.lexical().toUpperCase(Locale.ROOT):literal.lexical().toLowerCase(Locale.ROOT),literal.language().orElse(null));}
            case SAME_TERM -> bool(first.equals(value(args.get(1),row)));
            case EQ,NE -> {boolean equal=equal(first,value(args.get(1),row));yield bool(op==EQ?equal:!equal);}
            case LT,LE,GT,GE -> {
                var second=value(args.get(1),row);
                if(numeric(first)&&numeric(second)&&(Double.isNaN(number(first).floating())||Double.isNaN(number(second).floating())))yield bool(false);
                int comparison=compare(first,second);
                yield bool(switch(op){case LT->comparison<0;case LE->comparison<=0;case GT->comparison>0;default->comparison>=0;});
            }
            case ADD,SUBTRACT,MULTIPLY,DIVIDE -> arithmetic(op,number(first),number(value(args.get(1),row)));
            case CONTAINS,STARTS,ENDS -> {
                var a=string(first);var b=string(value(args.get(1),row));compatible(a,b);
                yield bool(switch(op){case CONTAINS->a.lexical().contains(b.lexical());case STARTS->a.lexical().startsWith(b.lexical());default->a.lexical().endsWith(b.lexical());});
            }
            case LANG_MATCHES -> {
                String tag=simple(first).toLowerCase(Locale.ROOT),range=simple(value(args.get(1),row)).toLowerCase(Locale.ROOT);
                yield bool(range.equals("*")?!tag.isEmpty():tag.equals(range)||tag.startsWith(range+"-"));
            }
            default -> throw new IllegalStateException("Unexpected expression: "+op);
        };
    }
    public static boolean ebv(Term term){
        if(!(term instanceof Term.Literal literal))throw ERROR;
        if(literal.datatype().value().equals(XSD+"boolean")){try{return booleanValue(literal);}catch(EvaluationError ignored){return false;}}
        if(isString(literal))return !literal.lexical().isEmpty();
        if(numeric(term)){
            try{NumberValue n=number(term);return n.kind()<2?n.decimal().signum()!=0:n.floating()!=0&&!Double.isNaN(n.floating());}catch(EvaluationError ignored){return false;}
        }
        throw ERROR;
    }
    private static boolean booleanValue(Term.Literal literal){
        return switch(literal.lexical().trim()){case "true","1"->true;case "false","0"->false;default->throw ERROR;};
    }
    private static boolean equal(Term left,Term right){
        if(numeric(left)&&numeric(right)){
            var a=number(left);var b=number(right);
            if(a.kind()>=2||b.kind()>=2){double x=promoted(a,b.kind()),y=promoted(b,a.kind());return x==y;}
            return a.decimal().compareTo(b.decimal())==0;
        }
        if(left instanceof Term.Literal a&&right instanceof Term.Literal b){
            if(a.datatype().value().equals(XSD+"boolean")&&b.datatype().value().equals(XSD+"boolean"))return booleanValue(a)==booleanValue(b);
            if(isString(a)&&isString(b))return a.language().equals(b.language())&&a.lexical().equals(b.lexical());
            if(a.equals(b))return true;
            throw ERROR;
        }
        return left.equals(right);
    }
    /** Predecoded total ordering key. Numeric promotion can have non-transitive ties, so it is
     * suitable for FILTER comparison but not a sort comparator. Exact numeric values refine those ties.
     */
    public static final class OrderKey implements Comparable<OrderKey> {
        private final Term term;
        private final int category,numericRank;
        private final BigDecimal numericValue;
        private final boolean booleanValue;
        private OrderKey(Term term,int category,int numericRank,BigDecimal numericValue,boolean booleanValue){
            this.term=term;this.category=category;this.numericRank=numericRank;this.numericValue=numericValue;this.booleanValue=booleanValue;
        }
        public Term term(){return term;}
        /** Additional decoded key state; the caller also accounts for the original RDF term. */
        public long retainedBytes(){return 64+(numericValue==null?0:64+(numericValue.unscaledValue().bitLength()+7L)/8);}
        @Override public int compareTo(OrderKey other){
            int kind=Integer.compare(category,other.category);if(kind!=0)return kind;
            if(Objects.equals(term,other.term))return 0;
            if(category==2){int rank=Integer.compare(numericRank,other.numericRank);return rank!=0?rank:numericRank==0?numericValue.compareTo(other.numericValue):0;}
            if(category==4)return Boolean.compare(booleanValue,other.booleanValue);
            if(term instanceof Term.Iri a&&other.term instanceof Term.Iri b)return a.value().compareTo(b.value());
            if(term instanceof Term.BlankNode a&&other.term instanceof Term.BlankNode b){int scope=a.scope().compareTo(b.scope());return scope!=0?scope:a.label().compareTo(b.label());}
            var a=(Term.Literal)term;var b=(Term.Literal)other.term;
            int type=a.datatype().value().compareTo(b.datatype().value());if(type!=0)return type;
            int lang=a.language().orElse("").compareTo(b.language().orElse(""));
            return lang!=0?lang:codepointCompare(a.lexical(),b.lexical());
        }
    }
    public static OrderKey orderKey(Term term){
        if(term==null)return new OrderKey(null,-1,0,null,false);
        if(term instanceof Term.BlankNode)return new OrderKey(term,0,0,null,false);
        if(term instanceof Term.Iri)return new OrderKey(term,1,0,null,false);
        if(numeric(term))try{
            var n=number(term);int rank=0;BigDecimal exact=n.decimal();
            if(n.kind()>=2){
                double value=n.floating();
                if(Double.isNaN(value))rank=2;else if(value==Double.NEGATIVE_INFINITY)rank=-1;else if(value==Double.POSITIVE_INFINITY)rank=1;
                else exact=new BigDecimal(value); // Exact binary value, not a rounded decimal spelling.
            }
            return new OrderKey(term,2,rank,exact,false);
        }catch(EvaluationError ignored){}
        var literal=(Term.Literal)term;
        if(isString(literal))return new OrderKey(term,3,0,null,false);
        if(literal.datatype().value().equals(XSD+"boolean"))try{return new OrderKey(term,4,0,null,booleanValue(literal));}catch(EvaluationError ignored){}
        return new OrderKey(term,5,0,null,false);
    }
    private static int codepointCompare(String left,String right){
        var x=left.codePoints().iterator();var y=right.codePoints().iterator();
        while(x.hasNext()&&y.hasNext()){int result=Integer.compare(x.nextInt(),y.nextInt());if(result!=0)return result;}
        return Boolean.compare(x.hasNext(),y.hasNext());
    }
    private static int compare(Term left,Term right){
        if(numeric(left)&&numeric(right)){
            var a=number(left);var b=number(right);
            if(a.kind()>=2||b.kind()>=2){double x=promoted(a,b.kind()),y=promoted(b,a.kind());return x==y?0:Double.compare(x,y);}
            return a.decimal().compareTo(b.decimal());
        }
        if(left instanceof Term.Literal a&&right instanceof Term.Literal b
                &&a.datatype().value().equals(XSD+"boolean")&&b.datatype().value().equals(XSD+"boolean"))
            return Boolean.compare(booleanValue(a),booleanValue(b));
        var a=string(left);var b=string(right);if(!a.language().equals(b.language()))throw ERROR;
        return codepointCompare(a.lexical(),b.lexical());
    }
    private record NumberValue(int kind,BigDecimal decimal,double floating){}
    private static boolean numeric(Term term){
        if(!(term instanceof Term.Literal literal)||!literal.datatype().value().startsWith(XSD))return false;
        String local=literal.datatype().value().substring(XSD.length());
        return INTEGERS.contains(local)||Set.of("decimal","float","double").contains(local);
    }
    private static NumberValue number(Term term){
        if(!numeric(term))throw ERROR;var literal=(Term.Literal)term;
        String local=literal.datatype().value().substring(XSD.length()),lexical=literal.lexical().trim();
        if(lexical.length()>MAX_SCALAR)throw new IllegalStateException("Expression numeric size limit exceeded");
        try{
            if(INTEGERS.contains(local)){
                if(!INTEGER.matcher(lexical).matches())throw ERROR;
                var n=new BigInteger(lexical);validateInteger(local,n);return new NumberValue(0,new BigDecimal(n),n.doubleValue());
            }
            if(local.equals("decimal")){
                if(!DECIMAL.matcher(lexical).matches())throw ERROR;
                var n=new BigDecimal(lexical);return new NumberValue(1,n,n.doubleValue());
            }
            double value=switch(lexical){case "INF"->Double.POSITIVE_INFINITY;case "-INF"->Double.NEGATIVE_INFINITY;case "NaN"->Double.NaN;
                default->{if(!FLOATING.matcher(lexical).matches())throw ERROR;yield Double.parseDouble(lexical);}};
            if(local.equals("float"))value=(float)value;return new NumberValue(local.equals("float")?2:3,null,value);
        }catch(NumberFormatException failure){throw ERROR;}
    }
    private static void validateInteger(String type,BigInteger n){
        int bits=switch(type){case "byte","unsignedByte"->8;case "short","unsignedShort"->16;case "int","unsignedInt"->32;case "long","unsignedLong"->64;default->0;};
        if(bits>0){
            boolean unsigned=type.startsWith("unsigned");var min=unsigned?BigInteger.ZERO:BigInteger.ONE.shiftLeft(bits-1).negate();
            var max=BigInteger.ONE.shiftLeft(unsigned?bits:bits-1).subtract(BigInteger.ONE);
            if(n.compareTo(min)<0||n.compareTo(max)>0)throw ERROR;
        }
        if(type.equals("nonNegativeInteger")&&n.signum()<0||type.equals("positiveInteger")&&n.signum()<=0
                ||type.equals("nonPositiveInteger")&&n.signum()>0||type.equals("negativeInteger")&&n.signum()>=0)throw ERROR;
    }
    private static double promoted(NumberValue value,int otherKind){
        int kind=Math.max(value.kind(),otherKind);return kind==2?(float)value.floating():value.floating();
    }
    private static Term arithmetic(RdfExpression.Op op,NumberValue a,NumberValue b){
        int kind=Math.max(a.kind(),b.kind());
        if(kind>=2){
            double x=promoted(a,b.kind()),y=promoted(b,a.kind());
            double result=switch(op){case ADD->x+y;case SUBTRACT->x-y;case MULTIPLY->x*y;case DIVIDE->x/y;default->throw ERROR;};
            if(kind==2)result=(float)result;
            String lexical=Double.isNaN(result)?"NaN":result==Double.POSITIVE_INFINITY?"INF":result==Double.NEGATIVE_INFINITY?"-INF":kind==2?Float.toString((float)result):Double.toString(result);
            if(Double.isFinite(result)){lexical=lexical.replace('E','e');if(!lexical.contains("e"))lexical+="e0";}
            return literal(lexical,kind==2?"float":"double");
        }
        if(a.decimal().precision()+b.decimal().precision()+Math.abs((long)a.decimal().scale())+Math.abs((long)b.decimal().scale())>MAX_SCALAR)
            throw new IllegalStateException("Expression numeric size limit exceeded");
        try{
            BigDecimal result=switch(op){case ADD->a.decimal().add(b.decimal());case SUBTRACT->a.decimal().subtract(b.decimal());
                case MULTIPLY->a.decimal().multiply(b.decimal());case DIVIDE->a.decimal().divide(b.decimal(),MathContext.DECIMAL128);default->throw ERROR;};
            boolean decimal=op==DIVIDE||kind==1;
            if(decimal){result=result.stripTrailingZeros();if(result.scale()<1)result=result.setScale(1);}
            return literal(result.toPlainString(),decimal?"decimal":"integer");
        }catch(ArithmeticException failure){throw ERROR;}
    }
    private static boolean isString(Term.Literal literal){return literal.datatype().value().equals(XSD+"string")||literal.language().isPresent();}
    private static Term.Literal string(Term term){if(term instanceof Term.Literal literal&&isString(literal))return literal;throw ERROR;}
    private static String simple(Term term){var literal=string(term);if(literal.language().isPresent())throw ERROR;return literal.lexical();}
    private static void compatible(Term.Literal a,Term.Literal b){if(b.language().isPresent()&&!a.language().equals(b.language()))throw ERROR;}
    private static Term.Literal literal(String lexical,String type){return new Term.Literal(lexical,new Term.Iri(XSD+type),Optional.empty());}
    private static Term.Literal text(String lexical,String language){
        return new Term.Literal(lexical,new Term.Iri(language==null?XSD+"string":"http://www.w3.org/1999/02/22-rdf-syntax-ns#langString"),Optional.ofNullable(language));
    }
    private static Term.Literal bool(boolean value){return literal(Boolean.toString(value),"boolean");}
    private static Term.Literal integer(long value){return literal(Long.toString(value),"integer");}
}
