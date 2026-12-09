package io.euphorya.sparql.internal.syntax;

import org.eclipse.rdf4j.query.MalformedQueryException;
import org.eclipse.rdf4j.query.parser.*;
import org.eclipse.rdf4j.query.parser.sparql.ast.*;
import java.io.StringReader;
import static org.eclipse.rdf4j.query.parser.sparql.ast.SyntaxTreeBuilderConstants.*;

/** Library syntax boundary for SPARQL's empty expression lists, rejected by RDF4J 6.1. */
public final class QuerySyntax {
    private QuerySyntax(){}
    public static ParsedOperation parse(String text,String base){
        text = ConstructSyntax.normalize(text);
        try{return operation(text,base);}
        catch(MalformedQueryException original){
            // Normalize only lexer-confirmed built-ins followed by NIL. Strings, IRIs, prefixed names
            // and comments cannot be mistaken for functions. Both replacements preserve expression errors.
            // COALESCE() always errors, like COALESCE(1/0); CONCAT() is the empty string, like CONCAT("").
            var lexer=new SyntaxTreeBuilderTokenManager(new JavaCharStream(new StringReader(text)));
            var normalized=new StringBuilder(text.length());boolean changed=false;
            try{
                var token=lexer.getNextToken();
                while(token.kind!=EOF){
                    normalized.append(token.image).append(' ');
                    if(token.kind==COALESCE||token.kind==CONCAT){
                        var next=lexer.getNextToken();
                        boolean empty=next.kind==NIL;
                        // A comment between the parentheses prevents the lexer from producing NIL.
                        if(next.kind==LPAREN){
                            var inside=lexer.getNextToken();empty=inside.kind==RPAREN;
                            if(!empty){normalized.append(next.image).append(' ');token=inside;continue;}
                        }
                        if(empty){
                            normalized.append(token.kind==COALESCE?"(1 / 0) ":"(\"\") ");
                            changed=true;token=lexer.getNextToken();
                        }else token=next;
                    }else token=lexer.getNextToken();
                }
            }catch(TokenMgrError ignored){throw original;}
            if(!changed)throw original;
            return operation(normalized.toString(),base);
        }
    }
    private static ParsedOperation operation(String text,String base){
        return QueryParserUtil.parseOperation(org.eclipse.rdf4j.query.QueryLanguage.SPARQL,text,base);
    }
}
