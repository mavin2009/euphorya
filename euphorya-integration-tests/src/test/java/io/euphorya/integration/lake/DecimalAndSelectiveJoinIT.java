package io.euphorya.integration.lake;

import io.euphorya.algebra.*;
import io.euphorya.connectors.*;
import io.euphorya.engine.*;
import io.euphorya.federation.*;
import io.euphorya.model.*;
import io.euphorya.source.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static io.euphorya.integration.lake.SemanticEnrichmentIT.*;
import static io.euphorya.source.QueryMetrics.Counter.*;
import static org.junit.jupiter.api.Assertions.*;

class DecimalAndSelectiveJoinIT {
    @TempDir Path dir;
    @Test void mixedDecimalsRemainExactThroughBothGraphViewsAndNumericExpressions() throws Exception {
        var path=dir.resolve("amounts.csv");Files.writeString(path,"id,amount,code\n1,9007199254740993.01,001\n2,0.1,002\n3,0.20,003\n4,1,004\n");
        var table=new CsvConnector().automaticTable(path,1<<20,budget());assertEquals(TableSource.Type.DECIMAL,table.schema().get("amount"));assertEquals(TableSource.Type.TEXT,table.schema().get("code"));
        var registration=AutoCatalog.builder("urn:lake:","default").add(new SourceSpec("f",SourceSpec.Kind.CSV,path.toUri(),Map.of()),"rows",table).build();
        try(var session=registration.open(budget())){
            var engine=new EuphoryaEngine(session.rdf("default",null),session.graph("default"));
            var rows=query(engine,QueryRequest.sparql("SELECT ?sum WHERE {?s <urn:lake:f/rows/column/amount> ?a FILTER(?a > 9007199254740993) BIND(?a+0.01 AS ?sum)}","urn:base:"));
            assertEquals(1,rows.size());assertEquals(new java.math.BigDecimal("9007199254740993.02"),new java.math.BigDecimal(((Term.Literal)rows.getFirst().values().get("sum")).lexical()));
            var graph=query(engine,QueryRequest.cypher("MATCH (n:rows) RETURN n.amount AS amount","default"));
            assertEquals(Set.of(new GraphValue.Decimal("9007199254740993.01"),new GraphValue.Decimal("0.1"),new GraphValue.Decimal("0.20"),new GraphValue.Decimal("1")),new HashSet<>(graph.stream().map(r->r.values().get("amount")).toList()));
            assertEquals(2,query(engine,QueryRequest.sparql("SELECT ?a WHERE {?s <urn:lake:f/rows/column/amount> ?a FILTER(?a < 1)}","urn:base:")).size());
        }
    }
    @Test void warmedSelectiveJoinReadsOnlyMatchingRowsWithoutProjectionRescan() throws Exception {
        var path=dir.resolve("wide.csv");var csv=new StringBuilder("key,value\n");for(int i=0;i<1000;i++)csv.append("k").append(i).append(",value").append(i).append('\n');Files.writeString(path,csv);
        var table=new CsvConnector().automaticTable(path,1<<20,budget());
        var registration=AutoCatalog.builder("urn:lake:","default").add(new SourceSpec("f",SourceSpec.Kind.CSV,path.toUri(),Map.of()),"rows",table,List.of("key"),List.of()).build();
        try(var session=registration.open(budget())){
            var engine=new EuphoryaEngine(session.rdf("default",null));var request=QueryRequest.sparql("SELECT ?v WHERE {?s <urn:lake:f/rows/column/key> 'k456' . ?s <urn:lake:f/rows/column/value> ?v}","urn:base:");
            for(int i=0;i<2;i++)try(var execution=engine.query(request,budget())){
                assertEquals("value456",((Term.Literal)execution.next().values().get("v")).lexical());assertFalse(execution.hasNext());
                if(i==1){assertEquals(2,execution.metrics().count(TABLE_ROWS));assertEquals(2,execution.metrics().count(SOURCE_INDEX_LOOKUPS));}
                assertEquals(0,execution.metrics().retainedBytes());
            }
        }
    }
    @Test void jdbcDecimalBindingsPreservePrecision() throws Exception {
        String url="jdbc:h2:mem:"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1";
        try(var db=java.sql.DriverManager.getConnection(url);var sql=db.createStatement()){
            sql.execute("CREATE TABLE AMOUNTS(ID VARCHAR PRIMARY KEY, AMOUNT DECIMAL(30,2))");sql.execute("INSERT INTO AMOUNTS VALUES('a',9007199254740993.01)");
        }
        var source=new JdbcConnector().table(()->java.sql.DriverManager.getConnection(url),"AMOUNTS");assertEquals(TableSource.Type.DECIMAL,source.schema().get("AMOUNT"));
        try(var snapshot=source.open(budget());var rows=snapshot.scan(Set.of("AMOUNT"),Map.of("AMOUNT",new GraphValue.Decimal("9007199254740993.01")),budget(),new QueryMetrics())){
            assertEquals(new GraphValue.Decimal("9007199254740993.01"),rows.next().get("AMOUNT"));assertFalse(rows.hasNext());
        }
    }
}
