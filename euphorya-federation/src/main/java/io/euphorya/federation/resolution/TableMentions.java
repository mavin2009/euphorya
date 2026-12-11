package io.euphorya.federation.resolution;

import io.euphorya.model.*;
import io.euphorya.source.*;
import io.euphorya.source.resolution.*;
import io.euphorya.source.support.SourceCursor;
import java.util.*;

/** Schema-bound mention extraction for any table connector. Fields map semantic roles explicitly;
 * no entity names, company suffix dictionaries, or copied row payloads are embedded in the engine.
 */
public final class TableMentions {
    private TableMentions() {}
    public record Field(String column, String role, Term.Iri type, Map<String,String> identifiers, Map<String,String> context) {
        public Field {identifiers=Map.copyOf(identifiers);context=Map.copyOf(context);Objects.requireNonNull(type);if(column==null||column.isBlank()||role==null||role.isBlank())throw new IllegalArgumentException("Field and role required");}
    }
    public static CloseableIterator<EntityMention> open(TableSource.Snapshot snapshot, Term.Iri source, String keyColumn,
                                                       List<Field> fields, QueryBudget budget, QueryMetrics metrics) {
        if(fields.isEmpty()||fields.size()>32)throw new IllegalArgumentException("Require 1..32 mention fields");
        var selected=new HashSet<String>();String key=column(snapshot,keyColumn);selected.add(key);
        var bound=new ArrayList<Field>();
        for(var f:fields){
            String name=column(snapshot,f.column());if(snapshot.schema().get(name)!=TableSource.Type.TEXT)throw new IllegalArgumentException("Mention columns require text");
            var ids=bind(snapshot,f.identifiers());var context=bind(snapshot,f.context());selected.add(name);selected.addAll(ids.values());selected.addAll(context.values());
            if(new HashSet<>(context.values()).size()!=context.size()||context.values().stream().anyMatch(c->c.equals(name)||ids.containsValue(c)))
                throw new IllegalArgumentException("Context evidence must use independent columns, not repeated names or identifiers");
            bound.add(new Field(name,f.role(),f.type(),ids,context));
        }
        if(bound.stream().map(Field::column).distinct().count()!=bound.size())throw new IllegalArgumentException("Mention fields must be distinct");
        String version=snapshot.version();var generation=snapshot.dataVersion();
        var rows=snapshot.scan(Set.copyOf(selected),Map.of(),budget,metrics);
        return new SourceCursor<EntityMention>(budget,metrics) {
            Map<String,GraphValue> row;int field=bound.size();
            protected EntityMention fetch(){
                while(true){
                    budget.check();if(!version.equals(snapshot.version())||generation.isPresent()&&!generation.equals(snapshot.dataVersion()))throw new IllegalStateException("Mention source generation changed");
                    if(field==bound.size()){if(!rows.hasNext())return null;row=rows.next();field=0;}
                    var f=bound.get(field++);String name=scalar(row.get(f.column()));if(name==null)continue;
                    String record=scalar(row.get(key));if(record==null)throw new IllegalArgumentException("Mention source requires non-null record keys");
                    var ids=values(row,f.identifiers());var context=values(row,f.context());
                    String location=record+"/"+f.column();
                    String identity=source.value().length()+":"+source.value()+version.length()+":"+version+record.length()+":"+record+f.column().length()+":"+f.column();
                    return new EntityMention(new Term.Iri("urn:euphorya:mention:"+EntityReconciler.hash(identity)),source,version,location,f.role(),name,
                            new EntityProfile(f.type(),Set.of(name),ids,context,Optional.empty()));
                }
            }
            protected void release(){row=null;rows.close();}
        };
    }
    private static String column(TableSource.Snapshot snapshot,String name){
        var matches=snapshot.schema().keySet().stream().filter(n->n.equalsIgnoreCase(name)).toList();
        if(matches.size()!=1)throw new IllegalArgumentException("Missing or ambiguous source column: "+name);return matches.getFirst();
    }
    private static Map<String,String> bind(TableSource.Snapshot snapshot,Map<String,String> mapping){var result=new TreeMap<String,String>();mapping.forEach((k,v)->result.put(k,column(snapshot,v)));return result;}
    private static Map<String,String> values(Map<String,GraphValue> row,Map<String,String> mapping){var result=new TreeMap<String,String>();mapping.forEach((k,v)->{String s=scalar(row.get(v));if(s!=null)result.put(k,s);});return result;}
    private static String scalar(GraphValue value){
        if(value==null||value==GraphValue.Null.INSTANCE)return null;
        String s=switch(value){case GraphValue.Text t->t.value();case GraphValue.Integer i->Long.toString(i.value());case GraphValue.Decimal d->d.lexical();case GraphValue.Bool b->Boolean.toString(b.value());default->throw new IllegalArgumentException("Identity evidence requires text, integer, decimal or boolean fields");};
        return s.isBlank()?null:s;
    }
}
