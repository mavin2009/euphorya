package io.euphorya.federation.internal.enrichment;

import io.euphorya.federation.enrichment.EnrichmentPlan;
import io.euphorya.model.Term;
import java.util.*;

/** Strict declarative vocabulary adapter: no source-specific column or entity dictionaries. */
public final class EnrichmentProperties {
    private EnrichmentProperties(){}
    public static EnrichmentPlan parse(Properties properties){
        var p=new Reader(properties);String profile=p.get("profile","custom");
        if(!Set.of("custom","wikidata-us-cities").contains(profile))throw new IllegalArgumentException("Unknown enrichment profile");
        String column=p.get("column","city"),language=p.get("language","en");
        var base=profile.equals("wikidata-us-cities")?EnrichmentPlan.wikidataUsCities(column,language):null;
        var labels=p.has("labels")?p.list("labels",8).stream().map(EnrichmentProperties::iri).toList():base==null?List.of(iri("http://www.w3.org/2000/01/rdf-schema#label")):base.labels();
        var graph=Optional.ofNullable(p.get("reference.graph",null)).filter(v->!v.isEmpty()).map(EnrichmentProperties::iri);
        var type=iri(p.get("type.predicate",base==null?"http://www.w3.org/1999/02/22-rdf-syntax-ns#type":base.typePredicate().value()));
        var subclass=iri(p.get("subclass.predicate",base==null?"http://www.w3.org/2000/01/rdf-schema#subClassOf":base.subclassPredicate().value()));
        var entity=iri(p.required("entity.type",base==null?null:base.entityType().value()));
        var constraints=new LinkedHashMap<Term.Iri,Term>();
        if(p.has("constraints")){
            for(String id:p.ids("constraints",16)){
                var predicate=iri(p.required("constraint."+id+".predicate",null));
                if(constraints.putIfAbsent(predicate,iri(p.required("constraint."+id+".iri",null)))!=null)throw new IllegalArgumentException("Duplicate constraint predicate");
            }
        }else if(p.has("constraint.predicate")||p.has("constraint.iri")){
            constraints.put(iri(p.required("constraint.predicate",null)),iri(p.required("constraint.iri",null)));
        }else if(base!=null)constraints.putAll(base.constraints());
        var projections=new ArrayList<EnrichmentPlan.Projection>();
        if(p.has("projections")){
            for(String id:p.ids("projections",16))projections.add(projection(p,"projection."+id+".",id,null));
        }else projections.add(projection(p,"projection.","state",base==null?null:base.projections().getFirst()));
        String defaultProjection=projections.isEmpty()?"@self":projections.getFirst().column();
        var contexts=new ArrayList<EnrichmentPlan.Context>();
        if(p.has("contexts")){
            for(String id:p.ids("contexts",8))contexts.add(context(p,"context."+id+".",defaultProjection));
        }else if(p.has("context.column"))contexts.add(context(p,"context.",defaultProjection));
        var matching=matching(p.get("text.match","folded"),false);
        var result=new EnrichmentPlan(column,labels,language,graph,type,subclass,entity,constraints,projections,
                p.integer("type.depth",8),p.integer("max-visited",4096),Long.parseLong(p.get("cache-bytes","1048576")),matching==EnrichmentPlan.Matching.FOLDED,contexts);
        p.finish();return result;
    }
    private static EnrichmentPlan.Projection projection(Reader p,String prefix,String column,EnrichmentPlan.Projection base){
        return new EnrichmentPlan.Projection(p.get(prefix+"column",base==null?column:base.column()),
                iri(p.required(prefix+"relation",base==null?null:base.relation().value())),
                iri(p.required(prefix+"type",base==null?null:base.targetType().value())),p.integer(prefix+"depth",base==null?8:base.maxDepth()));
    }
    private static EnrichmentPlan.Context context(Reader p,String prefix,String target){
        return new EnrichmentPlan.Context(p.required(prefix+"column",null),p.get(prefix+"projection",target),
                Optional.ofNullable(p.get(prefix+"predicate",null)).map(EnrichmentProperties::iri),p.get(prefix+"prefix",""),
                matching(p.get(prefix+"match","inherit"),true),p.bool(prefix+"required",true));
    }
    private static EnrichmentPlan.Matching matching(String value,boolean inherit){
        return switch(value){case "exact"->EnrichmentPlan.Matching.EXACT;case "folded"->EnrichmentPlan.Matching.FOLDED;
            case "inherit"->{if(!inherit)throw new IllegalArgumentException("Global text.match cannot inherit");yield EnrichmentPlan.Matching.INHERIT;}
            default->throw new IllegalArgumentException("Invalid text/context match mode");};
    }
    private static Term.Iri iri(String value){return new Term.Iri(value);}
    private static final class Reader {
        final Properties p;final Set<String> used=new HashSet<>();Reader(Properties p){this.p=Objects.requireNonNull(p);}
        boolean has(String key){return p.getProperty(key)!=null;}
        String get(String key,String fallback){used.add(key);return p.getProperty(key,fallback);}
        String required(String key,String fallback){var v=get(key,fallback);if(v==null||v.isBlank())throw new IllegalArgumentException("Missing enrichment setting: "+key);return v;}
        int integer(String key,int fallback){return Integer.parseInt(get(key,Integer.toString(fallback)));}
        boolean bool(String key,boolean fallback){var value=get(key,Boolean.toString(fallback));if(!Set.of("true","false").contains(value))throw new IllegalArgumentException("Invalid boolean setting: "+key);return Boolean.parseBoolean(value);}
        List<String> list(String key,int max){
            String value=get(key,"");var ids=value.isBlank()?List.<String>of():Arrays.stream(value.split(",",-1)).map(String::trim).toList();
            if(ids.size()>max||ids.stream().anyMatch(String::isBlank)||new HashSet<>(ids).size()!=ids.size())throw new IllegalArgumentException("Invalid list: "+key);return ids;
        }
        List<String> ids(String key,int max){var ids=list(key,max);if(ids.stream().anyMatch(id->!id.matches("[A-Za-z][A-Za-z0-9_-]*")))throw new IllegalArgumentException("Invalid declaration identifier: "+key);return ids;}
        void finish(){for(String key:p.stringPropertyNames())if(!used.contains(key))throw new IllegalArgumentException("Unknown or conflicting enrichment setting: "+key);}
    }
}
