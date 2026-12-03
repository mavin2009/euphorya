package io.euphorya.connectors.parquet.internal.schema;
import io.euphorya.connectors.parquet.*;

import io.euphorya.model.GraphValue;
import io.euphorya.source.TableSource;
import org.apache.parquet.schema.*;
import org.apache.parquet.example.data.Group;
import org.apache.parquet.filter2.predicate.*;
import org.apache.parquet.io.api.Binary;
import java.nio.charset.*;
import java.util.*;
import static org.apache.parquet.filter2.predicate.FilterApi.*;

/** Exact flat scalar profile. Unsupported logical types are rejected before row I/O. */
public final class ParquetColumns {
    private ParquetColumns() {}
    public static Map<String,TableSource.Type> schema(MessageType schema) {
        var result=new LinkedHashMap<String,TableSource.Type>();
        for(var field:schema.getFields()) {
            if(!field.isPrimitive()||field.isRepetition(Type.Repetition.REPEATED))throw unsupported(field);
            var p=field.asPrimitiveType();var logical=p.getLogicalTypeAnnotation();
            if(logical!=null&&!(logical instanceof LogicalTypeAnnotation.StringLogicalTypeAnnotation)
                    &&!(logical instanceof LogicalTypeAnnotation.IntLogicalTypeAnnotation i&&i.isSigned()))throw unsupported(field);
            result.put(field.getName(),switch(p.getPrimitiveTypeName()) {
                case BOOLEAN -> {if(logical!=null)throw unsupported(field);yield TableSource.Type.BOOLEAN;}
                case INT32,INT64 -> {if(logical!=null&&!(logical instanceof LogicalTypeAnnotation.IntLogicalTypeAnnotation))throw unsupported(field);yield TableSource.Type.INTEGER;}
                case FLOAT,DOUBLE -> {if(logical!=null)throw unsupported(field);yield TableSource.Type.FLOATING;}
                case BINARY -> {if(!(logical instanceof LogicalTypeAnnotation.StringLogicalTypeAnnotation))throw unsupported(field);yield TableSource.Type.TEXT;}
                default -> throw unsupported(field);
            });
        }
        return Map.copyOf(result);
    }
    public static GraphValue value(Group row,String column) {
        if(row.getFieldRepetitionCount(column)==0)return GraphValue.Null.INSTANCE;
        return switch(row.getType().getType(column).asPrimitiveType().getPrimitiveTypeName()) {
            case BOOLEAN -> new GraphValue.Bool(row.getBoolean(column,0));
            case INT32 -> new GraphValue.Integer(row.getInteger(column,0));
            case INT64 -> new GraphValue.Integer(row.getLong(column,0));
            case FLOAT -> floating(row.getFloat(column,0));
            case DOUBLE -> floating(row.getDouble(column,0));
            case BINARY -> {
                try {yield new GraphValue.Text(StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(row.getBinary(column,0).toByteBuffer()).toString());}
                catch(CharacterCodingException e){throw new IllegalArgumentException("Invalid Parquet UTF-8",e);}
            }
            default -> throw new IllegalArgumentException("Unsupported Parquet value");
        };
    }
    private static GraphValue floating(double value){if(!Double.isFinite(value))throw new IllegalArgumentException("Nonfinite source number");return new GraphValue.Floating(value);}
    public static FilterPredicate predicate(MessageType schema,Map<String,GraphValue> bindings) {
        FilterPredicate result=null;
        for(var binding:bindings.entrySet()) {
            String c=binding.getKey();if(c.contains("."))continue;GraphValue value=binding.getValue();boolean nil=value==GraphValue.Null.INSTANCE;
            FilterPredicate next=switch(schema.getType(c).asPrimitiveType().getPrimitiveTypeName()) {
                case INT64 -> nil||value instanceof GraphValue.Integer?eq(longColumn(c),nil?null:((GraphValue.Integer)value).value()):null;
                case INT32 -> {
                    if(nil)yield eq(intColumn(c),(Integer)null);
                    if(value instanceof GraphValue.Integer n&&n.value()>=Integer.MIN_VALUE&&n.value()<=Integer.MAX_VALUE)yield eq(intColumn(c),(int)n.value());
                    yield null;
                }
                case BOOLEAN -> nil||value instanceof GraphValue.Bool?eq(booleanColumn(c),nil?null:((GraphValue.Bool)value).value()):null;
                case BINARY -> nil||value instanceof GraphValue.Text?eq(binaryColumn(c),nil?null:Binary.fromString(((GraphValue.Text)value).value())):null;
                // Float ordering, NaN and signed zero need a separate pruning proof.
                default -> null;
            };
            if(next!=null)result=result==null?next:and(result,next);
        }
        return result;
    }
    private static UnsupportedOperationException unsupported(Type type){return new UnsupportedOperationException("Parquet flat scalar profile does not support: "+type);}
}
