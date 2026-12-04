package io.euphorya.federation.enrichment;

import io.euphorya.model.Term;
import java.util.*;

/** Reusable semantic roles, not a dictionary of source values or copied reference data. */
public record EnrichmentPlan(String column,List<Term.Iri> labels,String language,Optional<Term.Iri> referenceGraph,
        Term.Iri typePredicate,Term.Iri subclassPredicate,Term.Iri entityType,Map<Term.Iri,Term> constraints,
        List<Projection> projections,int typeDepth,int maxVisited,long cacheBytes,boolean folded,List<Context> contexts) {
    public enum Matching { INHERIT, EXACT, FOLDED }
    /** @self matches properties of the candidate itself; otherwise use a named derived projection. */
    public record Context(String column,String projection,Optional<Term.Iri> predicate,String prefix,Matching matching,boolean required){
        public Context(String column,String projection,Optional<Term.Iri> predicate,String prefix){this(column,projection,predicate,prefix,Matching.INHERIT,true);}
        public Context{name(column);name(projection);Objects.requireNonNull(predicate);Objects.requireNonNull(prefix);Objects.requireNonNull(matching);}
        public boolean folded(boolean inherited){return matching==Matching.FOLDED||matching==Matching.INHERIT&&inherited;}
    }
    public EnrichmentPlan(String column,List<Term.Iri> labels,String language,Optional<Term.Iri> referenceGraph,
            Term.Iri typePredicate,Term.Iri subclassPredicate,Term.Iri entityType,Map<Term.Iri,Term> constraints,
            List<Projection> projections,int typeDepth,int maxVisited,long cacheBytes){
        this(column,labels,language,referenceGraph,typePredicate,subclassPredicate,entityType,constraints,projections,typeDepth,maxVisited,cacheBytes,false,List.of());
    }
    public record Projection(String column,Term.Iri relation,Term.Iri targetType,int maxDepth){
        public Projection {name(column);Objects.requireNonNull(relation);Objects.requireNonNull(targetType);depth(maxDepth);}
    }
    public EnrichmentPlan {
        contexts=List.copyOf(contexts);if(contexts.size()>8)throw new IllegalArgumentException("At most eight context columns");
        for(var c:contexts)if(!c.projection().equals("@self")&&projections.stream().noneMatch(p->p.column().equals(c.projection())))throw new IllegalArgumentException("Unknown context projection");
        name(column);labels=List.copyOf(labels);constraints=Map.copyOf(constraints);projections=List.copyOf(projections);
        if(labels.isEmpty()||labels.size()>8||new HashSet<>(labels).size()!=labels.size())throw new IllegalArgumentException("Require 1..8 distinct label predicates");
        language=Objects.requireNonNull(language).toLowerCase(Locale.ROOT);Objects.requireNonNull(referenceGraph);
        if(!language.isEmpty()&&!language.matches("[a-z]+(?:-[a-z0-9]+)*"))throw new IllegalArgumentException("Invalid label language");
        Objects.requireNonNull(typePredicate);Objects.requireNonNull(subclassPredicate);Objects.requireNonNull(entityType);depth(typeDepth);
        if(projections.size()>16||constraints.size()>16||maxVisited<1||maxVisited>65536||cacheBytes<0||cacheBytes>64L<<20)throw new IllegalArgumentException("Invalid enrichment limits");
        var names=new HashSet<>(List.of(column,column+"_entity",column+"_status"));
        for(var p:projections)for(String n:List.of(p.column(),p.column()+"_entity",p.column()+"_status"))
            if(!names.add(n))throw new IllegalArgumentException("Conflicting enrichment column: "+n);
    }
    private static void name(String name){if(name==null||name.isBlank())throw new IllegalArgumentException("Column name required");}
    private static void depth(int n){if(n<1||n>32)throw new IllegalArgumentException("Traversal depth must be 1..32");}
    /** Standard Wikidata vocabulary only; every entity and administrative relationship comes from the imported graph. */
    public static EnrichmentPlan wikidataUsCities(String column,String language){
        return new EnrichmentPlan(column,List.of(iri("http://www.w3.org/2000/01/rdf-schema#label"),iri("http://www.w3.org/2004/02/skos/core#altLabel")),language,Optional.empty(),
                iri("http://www.wikidata.org/prop/direct/P31"),iri("http://www.wikidata.org/prop/direct/P279"),iri("http://www.wikidata.org/entity/Q515"),
                Map.of(iri("http://www.wikidata.org/prop/direct/P17"),iri("http://www.wikidata.org/entity/Q30")),
                List.of(new Projection("state",iri("http://www.wikidata.org/prop/direct/P131"),iri("http://www.wikidata.org/entity/Q35657"),8)),8,4096,1L<<20,true,List.of());
    }
    /** Properties support named projection/context/constraint lists as well as the legacy singular form. */
    public static EnrichmentPlan from(Properties properties){
        return io.euphorya.federation.internal.enrichment.EnrichmentProperties.parse(properties);
    }
    private static Term.Iri iri(String text){return new Term.Iri(text);}
}
