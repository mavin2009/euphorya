package io.euphorya.rdf.store.internal;

import io.euphorya.model.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Version-one exact term encoding for a dedicated RDF key/value store. */
public final class RdfCodec {
    private RdfCodec() {}
    public static byte[] quad(Quad quad) {
        return encode(out -> { out.writeByte(1); out.writeBoolean(quad.graph().isPresent());
            if (quad.graph().isPresent()) term(out, quad.graph().get());
            term(out,quad.subject()); term(out,quad.predicate()); term(out,quad.object()); });
    }
    public static byte[] graph(Term.Iri graph) { return encode(out -> { out.writeByte(2); term(out,graph); }); }
    public static Object decode(byte[] key) {
        try (var in = new DataInputStream(new ByteArrayInputStream(key))) {
            int kind = in.readUnsignedByte(); Object result;
            if (kind == 1) {
                Optional<Term> graph = in.readBoolean() ? Optional.of(term(in)) : Optional.empty();
                result = new Quad(graph,term(in),(Term.Iri)term(in),term(in));
            } else if (kind == 2) result = (Term.Iri)term(in);
            else throw new IOException("Unknown RDF key");
            if (in.available() != 0) throw new IOException("Trailing key bytes");
            return result;
        } catch (IOException | ClassCastException failure) { throw new IllegalStateException("Invalid RDF storage encoding",failure); }
    }
    /** Exact term identity shared by the disk dictionary; independent of numeric value equality. */
    public static byte[] termBytes(Term value){return encode(out->term(out,value));}
    public static Term decodeTerm(byte[] bytes){
        try(var in=new DataInputStream(new ByteArrayInputStream(bytes))){
            var value=term(in);if(in.available()!=0)throw new IOException("Trailing term bytes");return value;
        }catch(IOException e){throw new IllegalStateException("Invalid stored term",e);}
    }
    private interface Write { void write(DataOutputStream out) throws IOException; }
    private static byte[] encode(Write writer) {
        try { var bytes = new ByteArrayOutputStream(); try (var out = new DataOutputStream(bytes)) { writer.write(out); } return bytes.toByteArray(); }
        catch (IOException failure) { throw new IllegalStateException(failure); }
    }
    private static void text(DataOutputStream out,String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8); out.writeInt(bytes.length); out.write(bytes);
    }
    private static String text(DataInputStream in) throws IOException {
        int length = in.readInt(); if (length < 0 || length > in.available()) throw new IOException("Invalid string size");
        return StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(in.readNBytes(length))).toString();
    }
    private static void term(DataOutputStream out,Term term) throws IOException {
        switch (term) {
            case Term.Iri iri -> { out.writeByte(1); text(out,iri.value()); }
            case Term.BlankNode blank -> { out.writeByte(2); text(out,blank.scope()); text(out,blank.label()); }
            case Term.Literal literal -> { out.writeByte(3); text(out,literal.lexical()); text(out,literal.datatype().value()); out.writeBoolean(literal.language().isPresent()); if(literal.language().isPresent())text(out,literal.language().get()); }
        }
    }
    private static Term term(DataInputStream in) throws IOException {
        return switch(in.readUnsignedByte()) {
            case 1 -> new Term.Iri(text(in));
            case 2 -> new Term.BlankNode(text(in),text(in));
            case 3 -> new Term.Literal(text(in),new Term.Iri(text(in)),in.readBoolean()?Optional.of(text(in)):Optional.empty());
            default -> throw new IOException("Invalid term tag");
        };
    }
}
