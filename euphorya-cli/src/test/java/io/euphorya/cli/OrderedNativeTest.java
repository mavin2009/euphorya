package io.euphorya.cli;

import io.euphorya.algebra.QueryRequest;
import io.euphorya.engine.EuphoryaEngine;
import io.euphorya.model.*;
import io.euphorya.rdf.memory.MemoryRdfDataset;
import io.euphorya.rdf.store.IndexedRdfStore;
import io.euphorya.source.*;
import io.euphorya.storage.*;
import io.euphorya.storage.mvstore.MvStoreProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class OrderedNativeTest {
    @TempDir Path directory;
    QueryBudget budget(){return new QueryBudget(64L<<20,0,Instant.now().plusSeconds(60),()->false);}
    Term.Iri iri(String s){return new Term.Iri("urn:"+s);}
    record Result(List<QueryRow> rows,long examined,String reason){}
    Result execute(RdfDataset dataset,String text){
        var plan=new EuphoryaEngine(dataset).prepare(QueryRequest.sparql(text,"urn:test:"),budget());var rows=new ArrayList<QueryRow>();
        try(var execution=plan.execute(budget())){while(execution.hasNext())rows.add(execution.next());return new Result(rows,execution.metrics().count(QueryMetrics.Counter.EXAMINED),plan.planning().reason());}
    }
    @Test void coveringAndLegacyScansPreserveBindingsTermsAndRestart(){
        var quads=List.of(
            new Quad(Optional.empty(),iri("a"),iri("p"),new Term.Literal("Montréal",new Term.Iri("http://www.w3.org/1999/02/22-rdf-syntax-ns#langString"),Optional.of("fr"))),
            new Quad(Optional.empty(),iri("b"),iri("p"),iri("b")),
            new Quad(Optional.of(iri("g")),new Term.BlankNode("scope","label"),iri("p"),iri("a")),
            new Quad(Optional.of(iri("g")),iri("c"),iri("q"),new Term.Literal("007",new Term.Iri("http://www.w3.org/2001/XMLSchema#integer"),Optional.empty())));
        for(var provider:StorageProviders.discover().available())for(int format:List.of(2,3,4)){
            var config=StorageConfig.local(directory.resolve(provider.id()+"-"+format));
            try(var store=new IndexedRdfStore(StorageProviders.discover().open(provider.id(),config),0,budget())){}
            // Construct an empty historical-format store before loading; never relabel existing data.
            try(var kv=StorageProviders.discover().open(provider.id(),config);var tx=kv.begin(KeyValueStore.Mode.WRITE)){
                tx.put(new byte[]{0},new byte[]{(byte)format});tx.commit();
            }
            try(var store=new IndexedRdfStore(StorageProviders.discover().open(provider.id(),config),0,budget())){
                store.apply(List.of(RdfChange.add(quads)),budget());
            }
            try(var store=new IndexedRdfStore(StorageProviders.discover().open(provider.id(),config),0,budget());var snapshot=store.snapshot(false,budget())){
                var memory=new MemoryRdfDataset("default",quads);
                for(String query:List.of(
                    "SELECT ?s ?p ?o WHERE {?s ?p ?o} ORDER BY DESC(?s) ?p ?o",
                    "SELECT ?s ?o WHERE {?s <urn:p> ?o} ORDER BY ?s ?o",
                    "SELECT ?s WHERE {?s <urn:p> ?s} ORDER BY ?s",
                    "SELECT ?s ?o WHERE {GRAPH <urn:g> {?s <urn:p> ?o}} ORDER BY ?s ?o",
                    "SELECT ?g ?s ?p ?o WHERE {GRAPH ?g {?s ?p ?o}} ORDER BY ?g ?s ?p ?o",
                    "SELECT ?s WHERE {?s ?p ?o FILTER(isLiteral(?o))} ORDER BY ?s"))
                    assertEquals(execute(memory,query).rows(),execute(snapshot.dataset(),query).rows(),provider.id()+" format "+format+" "+query);
            }
        }
    }
    @Test void orderedSlicePreservesRdfOrderFiltersGraphsAndMutationAcrossRestart(){
        var quads=new ArrayList<Quad>();
        for(int i=2999;i>=0;i--)quads.add(new Quad(Optional.empty(),iri("s"+i),iri("p"),iri("o"+i)));
        for(String name:List.of("a","aa","aé","a\uD800\uDC00","a\uE000")){
            quads.add(new Quad(Optional.empty(),iri(name),iri("p"),iri("z")));
            quads.add(new Quad(Optional.empty(),new Term.BlankNode("scope",name),iri("p"),iri("z")));
        }
        quads.add(new Quad(Optional.empty(),iri("a"),iri("p"),new Term.Literal("literal",iri("datatype"),Optional.empty())));
        quads.add(new Quad(Optional.of(iri("g")),iri("named"),iri("p"),iri("z")));
        for(var provider:StorageProviders.discover().available()){
        var path=directory.resolve(provider.id());
        try(var store=new IndexedRdfStore(StorageProviders.discover().open(provider.id(),StorageConfig.local(path)),0,budget())){store.apply(List.of(RdfChange.add(quads)),budget());}
        try(var store=new IndexedRdfStore(StorageProviders.discover().open(provider.id(),StorageConfig.local(path)),0,budget())){
            try(var snapshot=store.snapshot(false,budget())){
                var estimate=snapshot.dataset().source(new io.euphorya.algebra.LogicalPlan.Match(new io.euphorya.algebra.GraphScope.Default(),new io.euphorya.algebra.Slot.Constant(iri("s1")),new io.euphorya.algebra.Slot.Variable("p"),new io.euphorya.algebra.Slot.Variable("o"))).statistics().estimatedRows();
                assertTrue(estimate<10,"Bound subject must use selectivity metadata: "+estimate);
                var expected=new MemoryRdfDataset("default",quads);
                for(String query:List.of(
                    "SELECT ?s ?p ?o WHERE {?s ?p ?o FILTER(isIRI(?o))} ORDER BY ?s ?p ?o OFFSET 4 LIMIT 12",
                    "SELECT ?s WHERE {?s ?p ?o FILTER(isIRI(?o) && isIRI(?s))} ORDER BY ?s LIMIT 20",
                    "SELECT ?s ?p ?o WHERE {GRAPH <urn:g> {?s ?p ?o FILTER(isIRI(?o))}} ORDER BY ?s ?p ?o LIMIT 20",
                    "SELECT ?s ?p ?o WHERE {?s ?p ?o FILTER(isIRI(?o))} ORDER BY DESC(?s) ?p ?o LIMIT 20",
                    "SELECT ?s ?p ?o WHERE {?s ?p ?o FILTER(isIRI(?o) || isLiteral(?o))} ORDER BY ?s ?p ?o LIMIT 20",
                    "SELECT ?s ?p ?o WHERE {?s ?p ?o FILTER(isIRI(?o))} ORDER BY ?s ?p ?o LIMIT 0")){
                    assertEquals(execute(expected,query).rows(),execute(snapshot.dataset(),query).rows(),query);
                }
                var fast=execute(snapshot.dataset(),"SELECT ?s ?p ?o WHERE {?s ?p ?o FILTER(isIRI(?o))} ORDER BY ?s ?p ?o LIMIT 10");
                assertEquals(10,fast.rows().size());assertTrue(fast.examined()<=10,fast.toString());assertTrue(fast.reason().contains("persisted ordering"));
            }
            var removed=quads.getFirst();store.apply(List.of(RdfChange.remove(List.of(removed)),new RdfChange(RdfChange.Kind.COPY_GRAPH,Optional.of(iri("copy")),List.of(),Optional.empty(),false)),budget());quads.remove(removed);
            try(var snapshot=store.snapshot(false,budget())){
                var query="SELECT ?s ?p ?o WHERE {?s ?p ?o FILTER(isIRI(?o))} ORDER BY ?s ?p ?o LIMIT 5000";
                assertEquals(execute(new MemoryRdfDataset("default",quads),query).rows(),execute(snapshot.dataset(),query).rows());
                assertEquals(execute(snapshot.dataset(),query).rows(),execute(snapshot.dataset(),query.replace("{?s ?p ?o FILTER(isIRI(?o))}","{GRAPH <urn:copy> {?s ?p ?o FILTER(isIRI(?o))}}" )).rows());
            }
        }
        }
    }
}
