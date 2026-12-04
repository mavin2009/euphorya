package io.euphorya.connectors.internal.shared;
import io.euphorya.source.support.AbstractTableSnapshot;
import io.euphorya.connectors.*;
import io.euphorya.source.*;
import io.euphorya.model.*;
import java.util.*;
public abstract class TableSnapshotBase extends AbstractTableSnapshot {
    protected TableSnapshotBase(Map<String,TableSource.Type> schema) { super(schema); }
    public static GraphValue decode(String text,TableSource.Type type) {
        if(text==null) return GraphValue.Null.INSTANCE;
        return switch(type) {
            case DECIMAL -> new GraphValue.Decimal(text);case TEXT -> new GraphValue.Text(text);
            case INTEGER -> new GraphValue.Integer(Long.parseLong(text));
            case FLOATING -> {double value=Double.parseDouble(text);if(!Double.isFinite(value))throw new IllegalArgumentException("Nonfinite source number");yield new GraphValue.Floating(value);}
            case BOOLEAN -> {if(!text.equalsIgnoreCase("true")&&!text.equalsIgnoreCase("false"))throw new IllegalArgumentException("Invalid boolean");yield new GraphValue.Bool(Boolean.parseBoolean(text));}
        };
    }
}
