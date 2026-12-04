package io.euphorya.rdf.store.internal;

import io.euphorya.model.*;
import io.euphorya.source.*;
import java.util.*;

/**
 * Graph-local resource-valued OWL RL rules: equality, equivalence, inverse,
 * symmetric/transitive/functional properties and selected contradiction checks.
 * Lists, restrictions, keys, datatype entailment and axiomatic triples are not implemented.
 */
public final class OwlRlClosure {
    private static final String OWL="http://www.w3.org/2002/07/owl#";
    private static final Term.Iri TYPE=iri("http://www.w3.org/1999/02/22-rdf-syntax-ns#type");
    private static final Term.Iri SUBCLASS=iri("http://www.w3.org/2000/01/rdf-schema#subClassOf");
    private static final Term.Iri SUBPROPERTY=iri("http://www.w3.org/2000/01/rdf-schema#subPropertyOf");
    private static final Term.Iri SAME=owl("sameAs"), DIFFERENT=owl("differentFrom"), INVERSE=owl("inverseOf"),
            EQUIV_CLASS=owl("equivalentClass"), EQUIV_PROPERTY=owl("equivalentProperty"),
            DISJOINT=owl("disjointWith"), PROPERTY_DISJOINT=owl("propertyDisjointWith");
    private static final Set<String> TYPES=Set.of("Class","ObjectProperty","DatatypeProperty","NamedIndividual","Ontology",
            "SymmetricProperty","TransitiveProperty","FunctionalProperty","InverseFunctionalProperty",
            "AsymmetricProperty","IrreflexiveProperty","Thing","Nothing");
    private static final Set<Term.Iri> PREDICATES=Set.of(SAME,DIFFERENT,INVERSE,EQUIV_CLASS,EQUIV_PROPERTY,DISJOINT,PROPERTY_DISJOINT);
    private record Key(Optional<Term> graph,Term predicate) {}
    private record Node(Optional<Term> graph,Term value) {}
    private final QueryBudget budget;
    private final int max;
    private final LinkedHashSet<Quad> all=new LinkedHashSet<>();
    private long bytes;
    private OwlRlClosure(int max,QueryBudget budget){this.max=max;this.budget=budget;}
    private static Term.Iri iri(String value){return new Term.Iri(value);}
    private static Term.Iri owl(String local){return iri(OWL+local);}
    private static boolean resource(Term term){return !(term instanceof Term.Literal);}
    private void add(Optional<Term> graph,Term subject,Term predicate,Term object){
        budget.check();
        if(!resource(subject)||!(predicate instanceof Term.Iri p))
            throw new UnsupportedOperationException("Generalized RDF/literal equality is outside owl2-rl-core");
        var q=new Quad(graph,subject,p,object);
        if(all.contains(q))return;
        long charge=RdfsClosure.charge(q);
        // Includes conservative allowance for iteration copies, relation indexes and equality adjacency.
        if(all.size()>=max||charge>budget.memoryBytes()/8-bytes)
            throw new RdfGraphStore.LimitExceeded("OWL inference working-set budget exceeded");
        bytes+=charge;all.add(q);
    }
    private static void validate(Quad q){
        if(q.predicate().value().startsWith(OWL)&&!PREDICATES.contains(q.predicate()))
            throw new UnsupportedOperationException("Unsupported OWL axiom: "+q.predicate().value());
        if(q.predicate().equals(TYPE)&&q.object() instanceof Term.Iri t&&t.value().startsWith(OWL)
                &&!TYPES.contains(t.value().substring(OWL.length())))
            throw new UnsupportedOperationException("Unsupported OWL class expression: "+t.value());
        if(PREDICATES.contains(q.predicate())&&!resource(q.object()))
            throw new UnsupportedOperationException("Literal OWL equality/schema terms are outside owl2-rl-core");
    }
    public static Set<Quad> compute(Set<Quad> asserted,int max,QueryBudget budget){
        var state=new OwlRlClosure(max,budget);
        for(var q:asserted){budget.check();validate(q);state.add(q.graph(),q.subject(),q.predicate(),q.object());}
        int size;
        do {
            size=state.all.size();budget.check();
            for(var q:RdfsClosure.compute(state.all,max,budget))state.add(q.graph(),q.subject(),q.predicate(),q.object());
            state.step();
        } while(size!=state.all.size());
        budget.check();return Set.copyOf(state.all);
    }
    private void step(){
        var rows=List.copyOf(all);
        var index=new HashMap<Key,List<Quad>>();
        var equal=new HashMap<Node,Set<Term>>();
        for(var q:rows){
            budget.check();validate(q);
            index.computeIfAbsent(new Key(q.graph(),q.predicate()),k->new ArrayList<>()).add(q);
            if(q.predicate().equals(SAME)){
                equal.computeIfAbsent(new Node(q.graph(),q.subject()),k->new HashSet<>()).add(q.object());
                equal.computeIfAbsent(new Node(q.graph(),q.object()),k->new HashSet<>()).add(q.subject());
                add(q.graph(),q.object(),SAME,q.subject());
            }
        }
        for(var q:rows){
            budget.check();var g=q.graph();var s=q.subject();var p=q.predicate();var o=q.object();
            // eq-ref and eq-rep-s/p/o; repeated rounds provide transitivity.
            add(g,s,SAME,s);add(g,p,SAME,p);if(resource(o))add(g,o,SAME,o);
            for(var same:equal.getOrDefault(new Node(g,s),Set.of()))add(g,same,p,o);
            for(var same:equal.getOrDefault(new Node(g,p),Set.of()))if(same instanceof Term.Iri)add(g,s,same,o);
            for(var same:equal.getOrDefault(new Node(g,o),Set.of()))add(g,s,p,same);
            if(p.equals(EQUIV_CLASS)){add(g,s,SUBCLASS,o);add(g,o,SUBCLASS,s);}
            if(p.equals(EQUIV_PROPERTY)){add(g,s,SUBPROPERTY,o);add(g,o,SUBPROPERTY,s);}
            if(p.equals(INVERSE)){
                for(var fact:lookup(index,g,s))if(resource(fact.object()))add(g,fact.object(),o,fact.subject());
                for(var fact:lookup(index,g,o))if(resource(fact.object()))add(g,fact.object(),s,fact.subject());
            }
            if(p.equals(TYPE)){
                if(o.equals(owl("Nothing")))inconsistent();
                var facts=lookup(index,g,s);
                if(o.equals(owl("SymmetricProperty")))
                    for(var f:facts){budget.check();if(resource(f.object()))add(g,f.object(),s,f.subject());}
                if(o.equals(owl("TransitiveProperty"))){
                    var outgoing=new HashMap<Term,List<Quad>>();
                    for(var f:facts){budget.check();outgoing.computeIfAbsent(f.subject(),k->new ArrayList<>()).add(f);}
                    for(var f:facts)for(var next:outgoing.getOrDefault(f.object(),List.of()))add(g,f.subject(),s,next.object());
                }
                if(o.equals(owl("FunctionalProperty"))||o.equals(owl("InverseFunctionalProperty"))){
                    boolean inverse=o.equals(owl("InverseFunctionalProperty"));
                    var groups=new HashMap<Term,Term>();
                    for(var f:facts){
                        budget.check();Term key=inverse?f.object():f.subject(),value=inverse?f.subject():f.object();
                        var previous=groups.putIfAbsent(key,value);
                        if(previous!=null&&!previous.equals(value))add(g,previous,SAME,value);
                    }
                }
                if(o.equals(owl("IrreflexiveProperty")))
                    for(var f:facts){budget.check();if(f.subject().equals(f.object()))inconsistent();}
                if(o.equals(owl("AsymmetricProperty")))
                    for(var f:facts){budget.check();if(resource(f.object())&&s instanceof Term.Iri property&&all.contains(new Quad(g,f.object(),property,f.subject())))inconsistent();}
            }
            if(p.equals(DIFFERENT)&&s.equals(o))inconsistent();
            if(p.equals(DISJOINT)){
                var members=new HashSet<Term>();
                for(var f:lookup(index,g,TYPE)){budget.check();if(f.object().equals(s))members.add(f.subject());}
                for(var f:lookup(index,g,TYPE)){budget.check();if(f.object().equals(o)&&members.contains(f.subject()))inconsistent();}
            }
            if(p.equals(PROPERTY_DISJOINT)&&o instanceof Term.Iri other)
                for(var f:lookup(index,g,s)){budget.check();if(all.contains(new Quad(g,f.subject(),other,f.object())))inconsistent();}
        }
    }
    private static List<Quad> lookup(Map<Key,List<Quad>> index,Optional<Term> graph,Term predicate){
        return index.getOrDefault(new Key(graph,predicate),List.of());
    }
    private static void inconsistent(){throw new RdfGraphStore.InconsistentOntology();}
}
