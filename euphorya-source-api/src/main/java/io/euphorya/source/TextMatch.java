package io.euphorya.source;

import io.euphorya.algebra.*;
import io.euphorya.model.*;
import io.euphorya.source.support.SourceCursor;
import java.text.Normalizer;
import java.util.*;

/** Explicit entity-label matching; never changes RDF term equality or source values. */
public record TextMatch(Optional<Term.Iri> graph,Term.Iri predicate,String text,String language,boolean folded) {
    public TextMatch {Objects.requireNonNull(graph);Objects.requireNonNull(predicate);Objects.requireNonNull(text);language=Objects.requireNonNull(language).toLowerCase(Locale.ROOT);}
    public static String fold(String value){return Normalizer.normalize(value,Normalizer.Form.NFKC).strip().toUpperCase(Locale.ROOT).toLowerCase(Locale.ROOT);}
    public String key(){return folded?fold(text):text;}
    public LogicalPlan.Match pattern(boolean bound){
        var scope=graph.<GraphScope>map(g->new GraphScope.Named(new Slot.Constant(g))).orElseGet(GraphScope.Default::new);
        var literal=new Term.Literal(text,new Term.Iri(language.isEmpty()?"http://www.w3.org/2001/XMLSchema#string":"http://www.w3.org/1999/02/22-rdf-syntax-ns#langString"),language.isEmpty()?Optional.empty():Optional.of(language));
        return new LogicalPlan.Match(scope,new Slot.Variable("entity"),new Slot.Constant(predicate),bound?new Slot.Constant(literal):new Slot.Variable("label"));
    }
    public boolean accepts(Term.Literal literal){return literal.language().orElse("").equals(language)
            &&literal.datatype().value().equals(language.isEmpty()?"http://www.w3.org/2001/XMLSchema#string":"http://www.w3.org/1999/02/22-rdf-syntax-ns#langString")
            &&(folded?fold(literal.lexical()):literal.lexical()).equals(key());}
    /** Correct bounded fallback for datasets without a text access path. */
    public ScanSource fallback(RdfDataset dataset){
        if(!folded)return dataset.source(pattern(true));
        var input=dataset.source(pattern(false));var match=this;
        return new ScanSource(){
            public Set<String> variables(){return Set.of("entity");}public Set<String> lookupVariables(){return Set.of();}
            public Statistics statistics(){return new Statistics(input.statistics().estimatedRows(),Map.of());}
            public CloseableIterator<QueryRow> open(Map<String,QueryValue> bindings,QueryBudget budget,QueryMetrics metrics){
                if(!bindings.isEmpty())throw new IllegalArgumentException("Text match takes no runtime bindings");
                var cursor=input.open(Map.of(),budget,metrics);
                return new SourceCursor<QueryRow>(budget,metrics){
                    protected QueryRow fetch(){while(cursor.hasNext()){budget.check();metrics.increment(QueryMetrics.Counter.TEXT_SCAN_ROWS);var row=cursor.next();
                        if(row.values().get("label") instanceof Term.Literal l&&match.accepts(l))return new QueryRow(Map.of("entity",row.values().get("entity")));}return null;}
                    protected void release(){cursor.close();}
                };
            }
        };
    }
}
