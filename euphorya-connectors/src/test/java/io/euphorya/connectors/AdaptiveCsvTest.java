package io.euphorya.connectors;

import io.euphorya.model.*;
import io.euphorya.source.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.jupiter.api.Assertions.*;
import static io.euphorya.source.QueryMetrics.Counter.*;

class AdaptiveCsvTest {
    @TempDir Path dir;
    QueryBudget budget(){return new QueryBudget(4L<<20,0,Instant.now().plusSeconds(30),()->false);}
    List<Map<String,GraphValue>> read(TableSource.Snapshot snapshot,Map<String,GraphValue> bound,QueryMetrics metrics) {
        var result=new ArrayList<Map<String,GraphValue>>();
        try(var rows=snapshot.scan(snapshot.schema().keySet(),bound,budget(),metrics)){rows.forEachRemaining(result::add);}
        assertEquals(metrics.count(CURSORS_OPENED),metrics.count(CURSORS_CLOSED));return result;
    }
    @Test void validatesWholeColumnsPreservesIdentifiersAndAmbiguousNumbers() throws Exception {
        var file=dir.resolve("types.csv");
        Files.writeString(file,"id,ref_id,age,active,score,code,huge,mixed,empty,missing\n001,0002,32,true,1.25,01,9223372036854775808,1,,\\N\n002,0003,-4,false,2.5,02,9223372036854775809,2.0,,\\N\n");
        var table=new CsvConnector().automaticTable(file,1L<<20,budget());
        assertEquals(2,table.discoveryRows());
        assertEquals(TableSource.Type.INTEGER,table.schema().get("age"));assertEquals(TableSource.Type.BOOLEAN,table.schema().get("active"));
        assertEquals(TableSource.Type.DECIMAL,table.schema().get("score"));
        for(String c:List.of("huge","mixed"))assertEquals(TableSource.Type.DECIMAL,table.schema().get(c));
        for(String c:List.of("id","ref_id","code","empty","missing"))assertEquals(TableSource.Type.TEXT,table.schema().get(c),c);
        try(var snapshot=table.open(budget())) {
            assertTrue(snapshot.indexedColumns().isEmpty());assertEquals(table.schema().keySet(),snapshot.lookupColumns());
            var rows=read(snapshot,Map.of(),new QueryMetrics());
            assertEquals(new GraphValue.Text("001"),rows.getFirst().get("id"));assertEquals(new GraphValue.Integer(32),rows.getFirst().get("age"));
            assertEquals(GraphValue.Null.INSTANCE,rows.getFirst().get("missing"));assertTrue(snapshot.indexedColumns().isEmpty());
        }
        // A late conflicting value changes the inferred whole-column type, not just the prefix.
        Files.writeString(file,"id,value\n"+"1,42\n".repeat(300)+"2,word\n");
        assertEquals(TableSource.Type.TEXT,new CsvConnector().automaticTable(file,1L<<20,budget()).schema().get("value"));
    }
    @Test void buildsOnlyDemandedColumnsAndReusesExactTypedPostings() throws Exception {
        var file=dir.resolve("rows.csv");var text=new StringBuilder("id,age,flag,name\n");
        for(int i=0;i<1000;i++)text.append(i).append(',').append(i%100).append(',').append(i%2==0).append(",Person").append(i).append('\n');
        Files.writeString(file,text);var table=new CsvConnector().automaticTable(file,2L<<20,budget());
        try(var snapshot=table.open(budget())) {
            var cold=new QueryMetrics();var warm=new QueryMetrics();var bound=Map.<String,GraphValue>of("age",new GraphValue.Integer(42));
            var expected=read(snapshot,bound,cold);assertEquals(10,expected.size());
            assertEquals(1000,cold.count(TABLE_ROWS));assertEquals(1000,cold.count(SOURCE_INDEX_BUILD_ROWS));
            assertEquals(1,cold.count(SOURCE_INDEX_PUBLICATIONS));assertEquals(Set.of("age"),snapshot.indexedColumns());
            assertEquals(0,snapshot.lookupSetupCost("age"));assertEquals(expected,read(snapshot,bound,warm));
            assertEquals(10,warm.count(TABLE_ROWS));assertEquals(0,warm.count(SOURCE_INDEX_BUILD_ROWS));
            read(snapshot,Map.of("flag",new GraphValue.Bool(true)),new QueryMetrics());
            assertEquals(Set.of("age","flag"),snapshot.indexedColumns());
            var residual=read(snapshot,Map.of("age",new GraphValue.Integer(42),"flag",new GraphValue.Bool(false)),new QueryMetrics());assertTrue(residual.isEmpty());
            assertTrue(snapshot.indexInfo().retainedBytes()<=2L<<20);
        }
        assertEquals(text.toString(),Files.readString(file));try(var files=Files.list(dir)){assertEquals(1,files.count());}
    }
    @Test void incompleteCancelledAndBudgetLimitedBuildsNeverPublish() throws Exception {
        var file=dir.resolve("rows.csv");Files.writeString(file,"id,name\n1,Same\n2,Same\n3,Last\n");
        var table=new CsvConnector().automaticTable(file,1L<<20,budget());
        try(var snapshot=table.open(budget())) {
            var metrics=new QueryMetrics();
            try(var rows=snapshot.scan(Set.of("name"),Map.of("name",new GraphValue.Text("Same")),budget(),metrics)){assertTrue(rows.hasNext());rows.next();}
            assertTrue(snapshot.indexedColumns().isEmpty());assertEquals(0,snapshot.indexInfo().retainedBytes());assertEquals(1,metrics.count(SOURCE_INDEX_ABORTS));
            var cancelled=new AtomicBoolean();var b=new QueryBudget(1L<<20,0,Instant.now().plusSeconds(30),cancelled::get);
            try(var rows=snapshot.scan(Set.of("name"),Map.of("name",new GraphValue.Text("Same")),b,new QueryMetrics())) {
                rows.next();cancelled.set(true);assertThrows(IllegalStateException.class,rows::hasNext);
            }
            assertTrue(snapshot.indexedColumns().isEmpty());assertEquals(0,snapshot.indexInfo().retainedBytes());
            assertEquals(2,read(snapshot,Map.of("name",new GraphValue.Text("Same")),new QueryMetrics()).size());assertEquals(Set.of("name"),snapshot.indexedColumns());
        }
        try(var snapshot=new CsvConnector().automaticTable(file,300,budget()).open(budget())) {
            var metrics=new QueryMetrics();assertEquals(2,read(snapshot,Map.of("name",new GraphValue.Text("Same")),metrics).size());
            assertEquals(TableSource.IndexInfo.State.BUDGET_FALLBACK,snapshot.indexInfo().state());assertEquals(0,snapshot.indexInfo().retainedBytes());
            var again=new QueryMetrics();read(snapshot,Map.of("name",new GraphValue.Text("Same")),again);assertEquals(0,again.count(SOURCE_INDEX_BUILDS));
        }
    }
    @Test void utf8MultilineNullDuplicatesAndGenerationChangesStayExact() throws Exception {
        var file=dir.resolve("rows.csv");Files.writeString(file,"id,name\r\n1,\"Ada😀\r\nLine\"\r\n2,\\N\r\n3,\"Ada😀\r\nLine\"\r\n4,\"\"\r\n");
        var table=new CsvConnector().automaticTable(file,1L<<20,budget());
        try(var snapshot=table.open(budget())) {
            for(var value:List.of(new GraphValue.Text("Ada😀\r\nLine"),GraphValue.Null.INSTANCE,new GraphValue.Text(""),new GraphValue.Text("absent"))) {
                var expected=read(snapshot,Map.of("name",value),new QueryMetrics());var metrics=new QueryMetrics();assertEquals(expected,read(snapshot,Map.of("name",value),metrics));
                assertEquals(expected.size(),metrics.count(TABLE_ROWS));
            }
            Files.writeString(file,"id,name\n1,Changed\n");Files.setLastModifiedTime(file,FileTime.from(Instant.now().plusSeconds(5)));
            assertThrows(IllegalStateException.class,()->read(snapshot,Map.of("name",new GraphValue.Text("Ada😀\r\nLine")),new QueryMetrics()));
        }
        assertThrows(IllegalStateException.class,()->table.open(budget()));
        assertEquals(1,new CsvConnector().automaticTable(file,1L<<20,budget()).discoveryRows());
    }
}
