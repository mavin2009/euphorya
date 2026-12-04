package io.euphorya.federation.internal.mapping;
import io.euphorya.federation.*;
import io.euphorya.source.*;
import io.euphorya.model.*;
import java.util.*;
import java.util.regex.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.io.*;
public final class MappingValues {
    private static final Pattern PLACEHOLDER=Pattern.compile("\\{([A-Za-z_][A-Za-z_0-9]*)}");
    public static Set<String> columns(GraphMapping.TermMap term) {
        var result=new HashSet<String>();
        if(term instanceof GraphMapping.TermMap.KeyIri k)result.addAll(k.columns());
        if(term instanceof GraphMapping.TermMap.IriColumn c)result.add(c.column());
        if(term instanceof GraphMapping.TermMap.LiteralColumn c)result.add(c.column());
        if(term instanceof GraphMapping.TermMap.IriTemplate t) {
            String remainder=PLACEHOLDER.matcher(t.template()).replaceAll("");
            if(remainder.contains("{")||remainder.contains("}"))throw new IllegalArgumentException("Invalid IRI template placeholder");
            var m=PLACEHOLDER.matcher(t.template());while(m.find())result.add(m.group(1));}
        return result;
    }
    public static String text(GraphValue v) {return switch(v) {
        case GraphValue.Text t -> t.value(); case GraphValue.Integer i -> Long.toString(i.value());
        case GraphValue.Decimal d -> d.lexical();case GraphValue.Floating f -> Double.toString(f.value());case GraphValue.Bool b -> Boolean.toString(b.value());
        default -> throw new IllegalArgumentException("Non-scalar mapped value");
    };}
    public static Term term(GraphMapping.TermMap map,Map<String,GraphValue> row) {
        return switch(map) {
            case GraphMapping.TermMap.KeyIri k -> {
                boolean missing=k.columns().stream().anyMatch(c->row.get(c)==null||row.get(c)==GraphValue.Null.INSTANCE);
                yield missing?null:new Term.Iri(k.prefix()+local("row",keys(k.columns(),row)));
            }
            case GraphMapping.TermMap.Constant c -> c.value();
            case GraphMapping.TermMap.IriColumn c -> {
                var v=row.get(c.column());yield v==null||v==GraphValue.Null.INSTANCE?null:new Term.Iri(text(v));
            }
            case GraphMapping.TermMap.LiteralColumn c -> {
                var v=row.get(c.column());yield v==null||v==GraphValue.Null.INSTANCE?null:new Term.Literal(text(v),c.datatype(),c.language());
            }
            case GraphMapping.TermMap.IriTemplate t -> {
                var matcher=PLACEHOLDER.matcher(t.template());var buffer=new StringBuilder();boolean missing=false;
                while(matcher.find()) {var v=row.get(matcher.group(1));if(v==null||v==GraphValue.Null.INSTANCE){missing=true;break;}
                    matcher.appendReplacement(buffer,Matcher.quoteReplacement(URLEncoder.encode(text(v),StandardCharsets.UTF_8).replace("+","%20").replace("*","%2A").replace("%7E","~")));}
                matcher.appendTail(buffer);yield missing?null:new Term.Iri(buffer.toString());
            }
        };
    }
    /** False proves that this mapping cannot produce the bound term; avoid a pointless full scan. */
    public static boolean bind(GraphMapping.TermMap map,Term value,Map<String,TableSource.Type> schema,Map<String,GraphValue> output) {
        if(value==null)return true;
        if(map instanceof GraphMapping.TermMap.Constant c)return c.value().equals(value);
        var candidate=new HashMap<String,GraphValue>();
        if(map instanceof GraphMapping.TermMap.IriColumn c){
            if(!(value instanceof Term.Iri iri))return false;candidate.put(c.column(),new GraphValue.Text(iri.value()));
        }else if(map instanceof GraphMapping.TermMap.LiteralColumn c) {
            if(!(value instanceof Term.Literal literal)||!literal.datatype().equals(c.datatype())||!literal.language().equals(c.language()))return false;
            try {candidate.put(c.column(),scalar(literal.lexical(),schema.get(c.column())));}
            catch(IllegalArgumentException ignored){return false;}
        }else if(map instanceof GraphMapping.TermMap.KeyIri k) {
            if(!(value instanceof Term.Iri iri)||!iri.value().startsWith(k.prefix()))return false;
            try {
                var decoded=decode(iri.value().substring(k.prefix().length()));
                if(!decoded.mapping().equals("row")||decoded.keys().size()!=k.columns().size())return false;
                for(int i=0;i<k.columns().size();i++)candidate.put(k.columns().get(i),decoded.keys().get(i));
            }catch(IllegalArgumentException ignored) {return false;}
        }else if(map instanceof GraphMapping.TermMap.IriTemplate t) {
            if(!(value instanceof Term.Iri iri))return false;
            var m=PLACEHOLDER.matcher(t.template());if(!m.find())return iri.value().equals(t.template());
            String column=m.group(1),prefix=t.template().substring(0,m.start()),suffix=t.template().substring(m.end());
            if(m.find())return true; // Compound templates are not invertible without additional rules.
            if(!iri.value().startsWith(prefix)||!iri.value().endsWith(suffix)||iri.value().length()<prefix.length()+suffix.length())return false;
            String raw=iri.value().substring(prefix.length(),iri.value().length()-suffix.length());
            try {candidate.put(column,scalar(URLDecoder.decode(raw.replace("+","%2B"),StandardCharsets.UTF_8),schema.get(column)));}
            catch(IllegalArgumentException ignored) {return false;}
        }else return true;
        if(!value.equals(term(map,candidate)))return false;
        for(var entry:candidate.entrySet()) {
            var previous=output.putIfAbsent(entry.getKey(),entry.getValue());
            if(previous!=null&&!previous.equals(entry.getValue()))return false;
        }
        return true;
    }
    public static Set<String> reversibleColumns(GraphMapping.TermMap map) {
        if(map instanceof GraphMapping.TermMap.IriColumn c)return Set.of(c.column());
        if(map instanceof GraphMapping.TermMap.LiteralColumn c)return Set.of(c.column());
        if(map instanceof GraphMapping.TermMap.KeyIri k)return Set.copyOf(k.columns());
        if(map instanceof GraphMapping.TermMap.IriTemplate t) {
            var matcher=PLACEHOLDER.matcher(t.template());
            if(matcher.find()){String column=matcher.group(1);if(!matcher.find())return Set.of(column);}
        }
        return Set.of();
    }
    public static GraphValue scalar(String value,TableSource.Type type) {return switch(type) {
        case DECIMAL -> new GraphValue.Decimal(value);case TEXT -> new GraphValue.Text(value);case INTEGER -> new GraphValue.Integer(Long.parseLong(value));
        case FLOATING -> {double number=Double.parseDouble(value);if(!Double.isFinite(number))throw new IllegalArgumentException("Finite floating key required");yield new GraphValue.Floating(number);}case BOOLEAN -> {
            if(!value.equals("true")&&!value.equals("false"))throw new IllegalArgumentException("Boolean key required");yield new GraphValue.Bool(Boolean.parseBoolean(value));}
    };}
    public static List<GraphValue> keys(List<String> columns,Map<String,GraphValue> row) {
        return columns.stream().map(c->{var v=row.get(c);if(v==null||v==GraphValue.Null.INSTANCE)throw new IllegalStateException("Null/missing identity column: "+c);return v;}).toList();
    }
    public static String local(String mapping,List<GraphValue> keys) {
        try {var bytes=new ByteArrayOutputStream();var out=new DataOutputStream(bytes);out.writeInt(keys.size());
            for(var v:keys) {out.writeByte(v instanceof GraphValue.Text?0:v instanceof GraphValue.Integer?1:v instanceof GraphValue.Floating?2:v instanceof GraphValue.Decimal?4:3);
                byte[] data=text(v).getBytes(StandardCharsets.UTF_8);out.writeInt(data.length);out.write(data);}
            return Base64.getUrlEncoder().withoutPadding().encodeToString(mapping.getBytes(StandardCharsets.UTF_8))+"."+Base64.getUrlEncoder().withoutPadding().encodeToString(bytes.toByteArray());
        }catch(IOException e){throw new UncheckedIOException(e);}
    }
    public record Decoded(String mapping,List<GraphValue> keys) {}
    public static Decoded decode(String local) {
        try {var parts=local.split("\\.",-1);if(parts.length!=2)throw new IllegalArgumentException("Unknown graph identity");
            String mapping=new String(Base64.getUrlDecoder().decode(parts[0]),StandardCharsets.UTF_8);
            var input=new DataInputStream(new ByteArrayInputStream(Base64.getUrlDecoder().decode(parts[1])));int count=input.readInt();
            if(count<1||count>256)throw new IllegalArgumentException("Invalid key tuple");var keys=new ArrayList<GraphValue>();
            for(int i=0;i<count;i++){int type=input.readUnsignedByte(),length=input.readInt();if(length<0||length>input.available())throw new IllegalArgumentException("Invalid key bytes");
                String value=new String(input.readNBytes(length),StandardCharsets.UTF_8);keys.add(scalar(value,TableSource.Type.values()[type]));}
            if(input.available()!=0)throw new IllegalArgumentException("Trailing key bytes");return new Decoded(mapping,List.copyOf(keys));
        }catch(IOException|IndexOutOfBoundsException e){throw new IllegalArgumentException("Invalid graph identity",e);}
    }
}
