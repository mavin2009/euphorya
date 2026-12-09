package io.euphorya.cluster.internal.protocol;

import io.euphorya.model.*;
import java.io.*;
import java.nio.charset.*;
import java.security.*;
import java.util.*;

/** Versioned, length-bounded encoding. No Java object deserialization on the wire. */
public final class MutationCodec {
    private MutationCodec() {}
    private static final int MAGIC=0x45504831;
    public record Command(String id, byte[] digest, List<RdfChange> changes) {
        public Command { digest=digest.clone();changes=List.copyOf(changes); }
        @Override public byte[] digest(){return digest.clone();}
    }
    public static byte[] encode(String id,List<RdfChange> changes,int maximum) {
        if(!id.matches("[A-Za-z0-9_-]{1,96}"))throw new IllegalArgumentException("Invalid request identity");
        try {
            var bytes=new ByteArrayOutputStream();
            var out=new DataOutputStream(new FilterOutputStream(bytes){
                int size;
                private void reserve(int n){if(n>maximum-size)throw new IllegalArgumentException("Mutation exceeds command budget");size+=n;}
                @Override public void write(int b)throws IOException{reserve(1);this.out.write(b);}
                @Override public void write(byte[] b,int off,int len)throws IOException{reserve(len);this.out.write(b,off,len);}
            });
            out.writeInt(MAGIC);string(out,id);out.writeInt(changes.size());
            var scopes=new LinkedHashMap<Term.BlankNode,String>();
            for(var change:changes){
                out.writeInt(change.kind().ordinal());optional(out,change.graph(),scopes,id);optional(out,change.sourceGraph(),scopes,id);
                out.writeBoolean(change.silent());out.writeInt(change.quads().size());
                for(var quad:change.quads()){
                    optional(out,quad.graph(),scopes,id);term(out,quad.subject(),scopes,id);term(out,quad.predicate(),scopes,id);term(out,quad.object(),scopes,id);
                }
            }
            out.flush();return bytes.toByteArray();
        }catch(IOException impossible){throw new UncheckedIOException(impossible);}
    }
    public static Command decode(byte[] bytes,int maximum) {
        if(bytes.length>maximum)throw new IllegalArgumentException("Command too large");
        try(var in=new DataInputStream(new ByteArrayInputStream(bytes))){
            if(in.readInt()!=MAGIC)throw new IOException("Unknown command version");
            String id=string(in);if(!id.matches("[A-Za-z0-9_-]{1,96}"))throw new IOException("Invalid identity");
            int count=count(in);var changes=new ArrayList<RdfChange>(Math.min(count,1024));
            for(int n=0;n<count;n++){
                int kind=in.readInt();if(kind<0||kind>=RdfChange.Kind.values().length)throw new IOException("Unknown mutation kind");
                var graph=iriOptional(in);var source=iriOptional(in);boolean silent=in.readBoolean();
                int size=count(in);var quads=new ArrayList<Quad>(Math.min(size,1024));
                for(int q=0;q<size;q++)quads.add(new Quad(optional(in),term(in),iri(in),term(in)));
                changes.add(new RdfChange(RdfChange.Kind.values()[kind],graph,quads,source,silent));
            }
            if(in.available()!=0)throw new IOException("Trailing command bytes");
            return new Command(id,MessageDigest.getInstance("SHA-256").digest(bytes),changes);
        }catch(IOException|GeneralSecurityException failure){throw new IllegalArgumentException("Invalid mutation command",failure);}
    }
    private static int count(DataInputStream in)throws IOException{int n=in.readInt();if(n<0||n>in.available())throw new IOException("Invalid count");return n;}
    public static void string(DataOutputStream out,String s)throws IOException{byte[] b=s.getBytes(StandardCharsets.UTF_8);out.writeInt(b.length);out.write(b);}
    public static String string(DataInputStream in)throws IOException{
        int size=in.readInt();if(size<0||size>in.available())throw new IOException("Invalid string length");
        return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(in.readNBytes(size))).toString();
    }
    private static void optional(DataOutputStream out,Optional<? extends Term> t,Map<Term.BlankNode,String> scopes,String id)throws IOException{out.writeBoolean(t.isPresent());if(t.isPresent())term(out,t.get(),scopes,id);}
    private static Optional<Term> optional(DataInputStream in)throws IOException{return in.readBoolean()?Optional.of(term(in)):Optional.empty();}
    private static Optional<Term.Iri> iriOptional(DataInputStream in)throws IOException{var value=optional(in);if(value.isEmpty())return Optional.empty();if(value.get() instanceof Term.Iri iri)return Optional.of(iri);throw new IOException("Expected graph IRI");}
    private static void term(DataOutputStream out,Term t,Map<Term.BlankNode,String> scopes,String id)throws IOException{
        switch(t){
            case Term.Iri iri -> {out.writeByte(1);string(out,iri.value());}
            case Term.BlankNode blank -> {out.writeByte(2);string(out,"cluster:"+id);string(out,scopes.computeIfAbsent(blank,key->"b"+scopes.size()));}
            case Term.Literal literal -> {out.writeByte(3);string(out,literal.lexical());string(out,literal.datatype().value());out.writeBoolean(literal.language().isPresent());if(literal.language().isPresent())string(out,literal.language().get());}
        }
    }
    private static Term term(DataInputStream in)throws IOException{
        return switch(in.readUnsignedByte()){
            case 1 -> new Term.Iri(string(in));
            case 2 -> new Term.BlankNode(string(in),string(in));
            case 3 -> new Term.Literal(string(in),new Term.Iri(string(in)),in.readBoolean()?Optional.of(string(in)):Optional.empty());
            default -> throw new IOException("Invalid term kind");
        };
    }
    private static Term.Iri iri(DataInputStream in)throws IOException{var t=term(in);if(t instanceof Term.Iri iri)return iri;throw new IOException("Expected predicate IRI");}
}
