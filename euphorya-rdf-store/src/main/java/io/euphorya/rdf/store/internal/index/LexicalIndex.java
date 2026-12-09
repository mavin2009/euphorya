package io.euphorya.rdf.store.internal.index;

import io.euphorya.model.Term;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;

/** Format-three resource SPO ordering. UTF-16 byte escaping preserves String.compareTo,
 * including prefix strings and supplementary characters. Literals never enter this index.
 * Blank subjects precede IRIs, ordered by scope then label, matching the RDF evaluator.
 */
public final class LexicalIndex {
    public static final byte PREFIX=0x50;
    private LexicalIndex() {}
    public static byte[] key(long graph,Term subject,Term.Iri predicate,Term object){
        if(!(object instanceof Term.Iri iri))return null;
        var out=new ByteArrayOutputStream();out.writeBytes(IndexLayout.key(PREFIX,graph));
        if(subject instanceof Term.BlankNode b){out.write(0);string(out,b.scope());string(out,b.label());}
        else if(subject instanceof Term.Iri s){out.write(1);string(out,s.value());}
        else return null;
        string(out,predicate.value());string(out,iri.value());return out.toByteArray();
    }
    private static void string(ByteArrayOutputStream out,String value){
        for(int i=0;i<value.length();i++){int c=value.charAt(i);octet(out,c>>>8);octet(out,c&255);}
        out.write(0);out.write(0);
    }
    private static void octet(ByteArrayOutputStream out,int value){out.write(value);if(value==0)out.write(255);}
}
