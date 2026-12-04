package io.euphorya.connectors.internal.csv;
import io.euphorya.connectors.*;

import io.euphorya.source.*;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.io.*;
import java.util.*;

/** Full-column validation, with bounded distinct-hash samples. Never promotes from a prefix sample. */
record CsvProfile(BasicFileAttributes generation, Map<String,TableSource.Type> schema,
                  long rows, Map<String,Long> distinctLowerBounds, String[] headers) {
    static CsvProfile discover(Path file, QueryBudget budget) {
        budget.check(); var pinned=CsvFiles.attributes(file);
        try(var parser=CsvFiles.open(file,0,null,false)) {
            var headers=parser.getHeaderNames();
            var types=new LinkedHashMap<String,TableSource.Type>();
            var hashes=new HashMap<String,Set<Integer>>();
            int samples=(int)Math.min(128,budget.memoryBytes()/Math.max(1,headers.size())/64);
            if(samples<1)throw new IllegalStateException("CSV profiling metadata exceeds query budget");
            headers.forEach(c->hashes.put(c,new HashSet<>())); long rows=0;
            for(var record:parser) {
                budget.check();
                if(!record.isConsistent())throw new IllegalArgumentException("CSV row width differs from header");
                rows++;
                for(String column:headers) {
                    String text=record.get(column); var values=hashes.get(column);
                    if(values.size()<samples)values.add(text.hashCode());
                    if(text.equals("\\N"))continue;
                    var type=column.equalsIgnoreCase("id")||column.toLowerCase(Locale.ROOT).endsWith("_id")
                            ?TableSource.Type.TEXT:classify(text);
                    types.merge(column,type,(a,b)->a==b?a:(a==TableSource.Type.INTEGER&&b==TableSource.Type.DECIMAL||b==TableSource.Type.INTEGER&&a==TableSource.Type.DECIMAL)?TableSource.Type.DECIMAL:TableSource.Type.TEXT);
                }
            }
            CsvFiles.unchanged(file,pinned);budget.check();
            headers.forEach(c->types.putIfAbsent(c,TableSource.Type.TEXT));
            var ndv=new HashMap<String,Long>();hashes.forEach((c,h)->ndv.put(c,(long)h.size()));
            return new CsvProfile(pinned,Map.copyOf(types),rows,Map.copyOf(ndv),headers.toArray(String[]::new));
        }catch(IOException e){throw new UncheckedIOException(e);}
    }
    private static TableSource.Type classify(String text) {
        if(text.equals("true")||text.equals("false"))return TableSource.Type.BOOLEAN;
        try { if(Long.toString(Long.parseLong(text)).equals(text))return TableSource.Type.INTEGER; }
        catch(NumberFormatException ignored) { }
        if(text.length()<=4096&&text.matches("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?"))return TableSource.Type.DECIMAL;
        try {
            double number=Double.parseDouble(text);
            if(Double.isFinite(number)&&Double.toString(number).equals(text))return TableSource.Type.FLOATING;
        }catch(NumberFormatException ignored) { }
        return TableSource.Type.TEXT;
    }
}
