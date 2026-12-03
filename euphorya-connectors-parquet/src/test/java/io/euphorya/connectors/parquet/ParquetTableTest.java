package io.euphorya.connectors.parquet;

import io.euphorya.model.*;
import io.euphorya.source.*;
import org.apache.parquet.hadoop.example.ExampleParquetWriter;
import org.apache.parquet.hadoop.metadata.CompressionCodecName;
import org.apache.parquet.example.data.simple.SimpleGroupFactory;
import org.apache.parquet.io.LocalOutputFile;
import org.apache.parquet.schema.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.jupiter.api.Assertions.*;
import static io.euphorya.source.QueryMetrics.Counter.*;

class ParquetTableTest {
    @TempDir Path dir;
    static QueryBudget budget(){return new QueryBudget(16L<<20,0,Instant.now().plusSeconds(30),()->false);}
    Path fixture(String name,CompressionCodecName codec) throws Exception {
        var path=dir.resolve(name);var schema=MessageTypeParser.parseMessageType("message rows { required int64 id; optional binary name (STRING); optional boolean active; optional double score; required binary payload (STRING); }");
        var factory=new SimpleGroupFactory(schema);
        try(var writer=ExampleParquetWriter.builder(new LocalOutputFile(path)).withType(schema).withCompressionCodec(codec)
                .withDictionaryEncoding(false).withRowGroupSize(8192).withPageSize(1024).withMinRowCountForPageSizeCheck(1).withMaxRowCountForPageSizeCheck(10).build()) {
            for(int i=0;i<100;i++) {
                var row=factory.newGroup().append("id",(long)i).append("payload","payload".repeat(500));
                if(i%7!=0)row.append("name","Name😀"+i).append("active",i%2==0).append("score",i+0.5);
                writer.write(row);
            }
        }
        return path;
    }
    static List<Map<String,GraphValue>> read(TableSource.Snapshot source,Set<String> columns,Map<String,GraphValue> bindings,QueryMetrics metrics) {
        var result=new ArrayList<Map<String,GraphValue>>();
        try(var cursor=source.scan(columns,bindings,budget(),metrics)){cursor.forEachRemaining(result::add);}
        assertEquals(metrics.count(CURSORS_OPENED),metrics.count(CURSORS_CLOSED));assertEquals(0,metrics.retainedBytes());return result;
    }
    @Test void discoversWithoutRowsProjectsAndPrunesWithExactResults() throws Exception {
        var path=fixture("rows.parquet",CompressionCodecName.UNCOMPRESSED);var table=ParquetTableSource.discover(path,budget());
        assertEquals(TableSource.Type.INTEGER,table.schema().get("id"));assertEquals(TableSource.Type.FLOATING,table.schema().get("score"));
        assertEquals(0,table.discoveryRows());assertTrue(table.discoveryBytes()<Files.size(path)/2);
        try(var snapshot=table.open(budget())) {
            assertEquals(100,snapshot.estimatedRows());
            var full=new QueryMetrics();var rows=read(snapshot,snapshot.schema().keySet(),Map.of(),full);
            var projected=new QueryMetrics();assertEquals(100,read(snapshot,Set.of("id"),Map.of(),projected).size());
            assertTrue(projected.count(SOURCE_BYTES)<full.count(SOURCE_BYTES)/3);
            for(int id:new int[]{0,42,99,1000}) {
                var metrics=new QueryMetrics();var actual=read(snapshot,Set.of("id","name"),Map.of("id",new GraphValue.Integer(id)),metrics);
                var expected=rows.stream().filter(r->r.get("id").equals(new GraphValue.Integer(id))).map(r->Map.of("id",r.get("id"),"name",r.get("name"))).toList();
                assertEquals(expected,actual);assertTrue(metrics.count(ROW_GROUPS_SKIPPED)>0);assertTrue(metrics.count(TABLE_ROWS)<100);
                if(id==42)System.out.printf("parquet bytes=%d->%d rows=%d->%d skipped_groups=%d discovery_bytes=%d%n",full.count(SOURCE_BYTES),metrics.count(SOURCE_BYTES),full.count(TABLE_ROWS),metrics.count(TABLE_ROWS),metrics.count(ROW_GROUPS_SKIPPED),table.discoveryBytes());
            }
            assertEquals(100,read(snapshot,Set.of(),Map.of(),new QueryMetrics()).size());
        }
    }
    @Test void supportedCodecsNullsResidualsAndWrongTypedBindingsAreExact() throws Exception {
        for(var codec:List.of(CompressionCodecName.GZIP,CompressionCodecName.SNAPPY,CompressionCodecName.ZSTD)) {
        var path=fixture(codec.name()+".parquet",codec);
        try(var snapshot=ParquetTableSource.discover(path,budget()).open(budget())) {
            assertEquals(15,read(snapshot,Set.of("id"),Map.of("name",GraphValue.Null.INSTANCE),new QueryMetrics()).size());
            assertEquals(1,read(snapshot,Set.of("id"),Map.of("name",new GraphValue.Text("Name😀10"),"active",new GraphValue.Bool(true)),new QueryMetrics()).size());
            assertTrue(read(snapshot,Set.of("id"),Map.of("name",new GraphValue.Text("Name😀10"),"active",new GraphValue.Bool(false)),new QueryMetrics()).isEmpty());
            assertTrue(read(snapshot,Set.of("id"),Map.of("id",new GraphValue.Text("10")),new QueryMetrics()).isEmpty());
            assertEquals(1,read(snapshot,Set.of("id"),Map.of("score",new GraphValue.Floating(10.5)),new QueryMetrics()).size());
        }
    }
    }
    @Test void cancellationMemoryLimitEarlyCloseAndGenerationChangeReleaseBuffers() throws Exception {
        var path=fixture("life.parquet",CompressionCodecName.UNCOMPRESSED);var table=ParquetTableSource.discover(path,budget());
        try(var snapshot=table.open(budget())) {
            var cancelled=new AtomicBoolean();var b=new QueryBudget(16L<<20,0,Instant.now().plusSeconds(30),cancelled::get);var metrics=new QueryMetrics();
            try(var cursor=snapshot.scan(snapshot.schema().keySet(),Map.of(),b,metrics)) {
                cursor.next();assertTrue(metrics.retainedBytes()>0);cancelled.set(true);assertThrows(IllegalStateException.class,cursor::hasNext);
            }
            assertEquals(0,metrics.retainedBytes());assertEquals(metrics.count(CURSORS_OPENED),metrics.count(CURSORS_CLOSED));
            var small=new QueryBudget(1024,0,Instant.now().plusSeconds(30),()->false);var limited=new QueryMetrics();
            // Discovery/row-group capacity can reject before any result, but never leak buffers.
            try(var cursor=snapshot.scan(snapshot.schema().keySet(),Map.of(),small,limited)) {
                assertThrows(IllegalStateException.class,cursor::hasNext);
            }
            assertEquals(0,limited.retainedBytes());assertEquals(limited.count(CURSORS_OPENED),limited.count(CURSORS_CLOSED));
            var early=new QueryMetrics();try(var cursor=snapshot.scan(Set.of("id"),Map.of(),budget(),early)){cursor.next();}
            assertEquals(0,early.retainedBytes());
            Files.setLastModifiedTime(path,FileTime.from(Instant.now().plusSeconds(3)));
            assertThrows(IllegalStateException.class,()->snapshot.scan(Set.of("id"),Map.of(),budget(),new QueryMetrics()));
        }
        assertThrows(IllegalStateException.class,()->table.open(budget()));
    }
    @Test void batchFallbackPreservesProjectionNullsDuplicatesAndPruning() throws Exception {
        var path = fixture("batch.parquet", CompressionCodecName.UNCOMPRESSED);
        var probes = List.of(Map.<String,GraphValue>of("id", new GraphValue.Integer(42)),
                Map.<String,GraphValue>of("name", GraphValue.Null.INSTANCE),
                Map.<String,GraphValue>of("id", new GraphValue.Integer(42)),
                Map.<String,GraphValue>of("id", new GraphValue.Integer(1000)));
        try (var snapshot = ParquetTableSource.discover(path, budget()).open(budget())) {
            var expected = new ArrayList<TableSource.ProbeRow>();
            for (int i = 0; i < probes.size(); i++) {
                int index = i;
                read(snapshot, Set.of("name"), probes.get(i), new QueryMetrics())
                        .forEach(row -> expected.add(new TableSource.ProbeRow(index, row)));
            }
            var metrics = new QueryMetrics(); var actual = new ArrayList<TableSource.ProbeRow>();
            try (var cursor = snapshot.scanBatch(Set.of("name"), probes, budget(), metrics)) {
                cursor.forEachRemaining(actual::add);
            }
            assertEquals(expected, actual); assertEquals(17, actual.size());
            assertEquals(1, snapshot.batchAccess().maxRequestsPerRead());
            assertTrue(metrics.count(ROW_GROUPS_SKIPPED) > 0);
            assertEquals(0, metrics.retainedBytes()); assertEquals(metrics.count(CURSORS_OPENED), metrics.count(CURSORS_CLOSED));
        }
    }
    @Test void unsupportedLogicalTypesAndTruncatedFilesFailExplicitly() throws Exception {
        var path=dir.resolve("date.parquet");var type=MessageTypeParser.parseMessageType("message rows { required int64 id; optional int32 day (DATE); }");
        try(var writer=ExampleParquetWriter.builder(new LocalOutputFile(path)).withType(type).withCompressionCodec(CompressionCodecName.UNCOMPRESSED).build()) {
            writer.write(new SimpleGroupFactory(type).newGroup().append("id",1L).append("day",1));
        }
        assertThrows(UnsupportedOperationException.class,()->ParquetTableSource.discover(path,budget()));
        Files.write(dir.resolve("broken.parquet"),new byte[20]);
        assertThrows(IllegalArgumentException.class,()->ParquetTableSource.discover(dir.resolve("broken.parquet"),budget()));
    }
}
