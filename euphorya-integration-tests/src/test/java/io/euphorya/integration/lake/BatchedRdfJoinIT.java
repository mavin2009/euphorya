package io.euphorya.integration.lake;

import io.euphorya.algebra.*;
import io.euphorya.connectors.*;
import io.euphorya.engine.*;
import io.euphorya.federation.*;
import io.euphorya.model.*;
import io.euphorya.planner.PlannerOptions;
import io.euphorya.source.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.net.URI;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import static io.euphorya.source.QueryMetrics.Counter.*;
import static org.junit.jupiter.api.Assertions.*;

class BatchedRdfJoinIT {
    @TempDir Path directory;
    static QueryBudget budget(){return new QueryBudget(8L<<20,0,Instant.now().plusSeconds(30),()->false);}
    static GraphMapping mapping(String id,String subject,String predicate,GraphMapping.TermMap object) {
        return new GraphMapping(id,id,id,new GraphScope.Default(),new GraphMapping.TermMap.IriTemplate(subject),
                List.of(new GraphMapping.Property(new Term.Iri(predicate),object)),List.of("ID"));
    }
    @Test void csvToJdbcJoinUsesTwoReadsInsteadOfSixtyFourWithIdenticalBags() throws Exception {
        String url="jdbc:h2:mem:"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1";
        try(var db=DriverManager.getConnection(url);var sql=db.createStatement()) {
            sql.execute("CREATE TABLE PEOPLE (ID BIGINT PRIMARY KEY, NAME VARCHAR)");
            for(int i=0;i<64;i++)sql.execute("INSERT INTO PEOPLE VALUES("+i+",'name"+i+"')");
        }
        var csv=new StringBuilder("ID,PERSON\n");
        for(int i=0;i<64;i++)csv.append(i).append(',').append(i%63).append('\n'); // duplicate lookup, distinct RDF subjects
        var path=directory.resolve("links.csv");Files.writeString(path,csv);
        var mappings=List.<VirtualGraphMapping>of(
                mapping("LINKS","urn:link:{ID}","urn:person",new GraphMapping.TermMap.IriTemplate("urn:person:{PERSON}")),
                mapping("PEOPLE","urn:person:{ID}","urn:name",new GraphMapping.TermMap.LiteralColumn("NAME",
                        new Term.Iri("http://www.w3.org/2001/XMLSchema#string"),Optional.empty())));
        var catalog=new Catalog(1,Map.of(
                "LINKS",new SourceSpec("LINKS",SourceSpec.Kind.CSV,path.toUri(),Map.of()),
                "PEOPLE",new SourceSpec("PEOPLE",SourceSpec.Kind.JDBC,URI.create("urn:db"),Map.of())),mappings);
        var tables=Map.of(
                new FederatedSession.Table("LINKS","LINKS"),new CsvConnector().table(path,Map.of("ID",TableSource.Type.INTEGER,"PERSON",TableSource.Type.INTEGER)),
                new FederatedSession.Table("PEOPLE","PEOPLE"),new JdbcConnector().table(()->DriverManager.getConnection(url),"PEOPLE",Map.of("ID",TableSource.Type.INTEGER,"NAME",TableSource.Type.TEXT)));
        Map<QueryRow,Long> baseline=null;
        for(boolean batch:List.of(false,true)) {
            try(var session=FederatedSession.open(catalog,tables,budget())) {
                var engine=new EuphoryaEngine(session.rdf("default",null));
                // Complete one CSV-only scan to publish source cardinality before either comparison.
                try(var warm=engine.query(QueryRequest.sparql("SELECT ?link ?person WHERE {?link <urn:person> ?person}","urn:base:"),budget())) {
                    warm.forEachRemaining(row->{});
                }
                var options=new PlannerOptions(8L<<20,10,100_000,true,false,true,true,batch);
                var request=QueryRequest.sparql("SELECT ?link ?name WHERE {?link <urn:person> ?person . ?person <urn:name> ?name}","urn:base:");
                var prepared=engine.prepare(request,options,budget());
                assertEquals(batch?io.euphorya.planner.PhysicalPlan.Algorithm.BATCHED_INDEX_NESTED_LOOP:io.euphorya.planner.PhysicalPlan.Algorithm.INDEX_NESTED_LOOP,
                        assertInstanceOf(io.euphorya.planner.PhysicalPlan.Join.class,prepared.plan().root()).algorithm());
                var bag=new HashMap<QueryRow,Long>();
                try(var execution=prepared.execute(budget())) {
                    execution.forEachRemaining(row->bag.merge(row,1L,Long::sum));
                    assertEquals(64,bag.values().stream().mapToLong(Long::longValue).sum());
                    assertEquals(batch?2:0,execution.metrics().count(SQL_BATCH_READS));
                    assertEquals(batch?2:64,execution.metrics().count(SQL_PUSHDOWNS));
                    assertEquals(batch?64:0,execution.metrics().count(BATCH_JOIN_INPUT_ROWS));
                    assertEquals(0,execution.metrics().retainedBytes());
                    assertEquals(execution.metrics().count(CURSORS_OPENED),execution.metrics().count(CURSORS_CLOSED));
                    System.out.println("rdf_batch enabled="+batch+" metrics="+execution.metrics().counters());
                }
                if(baseline==null)baseline=bag;else assertEquals(baseline,bag);
                var filtered=QueryRequest.sparql(request.text().replace("}"," FILTER(STRSTARTS(?name,'name1'))}")+" ORDER BY ?name ?link","urn:base:");
                try(var execution=engine.prepare(filtered,options,budget()).execute(budget())){
                    var rows=new ArrayList<QueryRow>();execution.forEachRemaining(rows::add);
                    assertEquals(11,rows.size());
                    assertTrue(rows.stream().allMatch(row->((Term.Literal)row.values().get("name")).lexical().startsWith("name1")));
                    assertEquals(batch?2:0,execution.metrics().count(SQL_BATCH_READS));
                    assertEquals(batch?2:64,execution.metrics().count(SQL_PUSHDOWNS));
                    assertEquals(0,execution.metrics().retainedBytes());
                    assertEquals(execution.metrics().count(CURSORS_OPENED),execution.metrics().count(CURSORS_CLOSED));
                }
                for(int limit:List.of(0,1)) {
                    try(var execution=engine.prepare(QueryRequest.sparql(request.text()+" LIMIT "+limit,"urn:base:"),options,budget()).execute(budget())) {
                        var rows=new ArrayList<QueryRow>();execution.forEachRemaining(rows::add);assertEquals(limit,rows.size());
                        assertEquals(0,execution.metrics().retainedBytes());
                        assertEquals(batch&&limit==1?1:0,execution.metrics().count(SQL_BATCH_READS));
                        assertEquals(execution.metrics().count(CURSORS_OPENED),execution.metrics().count(CURSORS_CLOSED));
                    }
                }
            }
        }
    }
    @Test void unsupportedKeyMetadataKeepsScalarReaderUsable() throws Exception {
        String url="jdbc:h2:mem:"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1";
        try(var db=DriverManager.getConnection(url);var sql=db.createStatement()) {
            sql.execute("CREATE TABLE PEOPLE(ID BIGINT PRIMARY KEY)");sql.execute("INSERT INTO PEOPLE VALUES(1)");
        }
        JdbcConnector.Connections connections=()->{
            var db=DriverManager.getConnection(url);
            return (Connection)java.lang.reflect.Proxy.newProxyInstance(Connection.class.getClassLoader(),new Class<?>[]{Connection.class},(proxy,method,args)->{
                if(method.getName().equals("getMetaData")){
                    var metadata=db.getMetaData();
                    return java.lang.reflect.Proxy.newProxyInstance(DatabaseMetaData.class.getClassLoader(),new Class<?>[]{DatabaseMetaData.class},(p,m,a)->{
                        if(m.getName().equals("getPrimaryKeys"))throw new SQLFeatureNotSupportedException("No primary key metadata");
                        try{return m.invoke(metadata,a);}catch(java.lang.reflect.InvocationTargetException failure){throw failure.getCause();}
                    });
                }
                try{return method.invoke(db,args);}catch(java.lang.reflect.InvocationTargetException failure){throw failure.getCause();}
            });
        };
        try(var snapshot=new JdbcConnector().table(connections,"PEOPLE",Map.of("ID",TableSource.Type.INTEGER)).open(budget())) {
            assertTrue(snapshot.lookupColumns().isEmpty());
            try(var rows=snapshot.scan(Set.of("ID"),Map.of(),budget(),new QueryMetrics())) {
                assertEquals(new GraphValue.Integer(1),rows.next().get("ID"));assertFalse(rows.hasNext());
            }
        }
    }
    @Test void compositePrimaryKeyDoesNotAdvertiseUniqueScalarLookup() throws Exception {
        String url="jdbc:h2:mem:"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1";
        try(var db=DriverManager.getConnection(url);var sql=db.createStatement()){sql.execute("CREATE TABLE PAIRS(A BIGINT,B BIGINT,PRIMARY KEY(A,B))");}
        try(var snapshot=new JdbcConnector().table(()->DriverManager.getConnection(url),"PAIRS",Map.of("A",TableSource.Type.INTEGER,"B",TableSource.Type.INTEGER)).open(budget())) {
            assertTrue(snapshot.lookupColumns().isEmpty());
        }
    }
}
