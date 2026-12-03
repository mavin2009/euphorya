package io.euphorya.connectors.parquet;
import io.euphorya.connectors.parquet.internal.io.ParquetInput;
import io.euphorya.connectors.parquet.internal.schema.ParquetColumns;
import io.euphorya.source.support.SourceCursor;
import io.euphorya.source.support.AbstractTableSnapshot;

import io.euphorya.model.*;
import io.euphorya.source.*;
import org.apache.parquet.ParquetReadOptions;
import org.apache.parquet.conf.PlainParquetConfiguration;
import org.apache.parquet.hadoop.ParquetFileReader;
import org.apache.parquet.hadoop.metadata.ParquetMetadata;
import org.apache.parquet.filter2.statisticslevel.StatisticsFilter;
import org.apache.parquet.column.page.PageReadStore;
import org.apache.parquet.io.*;
import org.apache.parquet.example.data.Group;
import org.apache.parquet.example.data.simple.convert.GroupRecordConverter;
import org.apache.parquet.schema.MessageType;
import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import static io.euphorya.source.QueryMetrics.Counter.*;

/** Optional local Parquet adapter: automatic footer schema, projection and exact residual equality.
 * Existing footer statistics provide row-group indexes without a new payload/index build.
 */
public final class ParquetTableSource implements TableSource {
    private final Path file;
    private final BasicFileAttributes generation;
    private final ParquetMetadata footer;
    private final Map<String,Type> schema;
    private final long metadataBytes;
    private ParquetTableSource(Path file,QueryBudget budget) {
        this.file=file.toAbsolutePath().normalize();generation=attributes();
        var metrics=new QueryMetrics();
        try(var reader=openReader(budget,metrics,false)) {
            footer=reader.getFooter();
            if(footer.getFileMetaData().getKeyValueMetaData().containsKey("geo"))
                throw new UnsupportedOperationException("GeoParquet requires a geometry/CRS adapter");
            schema=ParquetColumns.schema(footer.getFileMetaData().getSchema());
            for(var block:footer.getBlocks())for(var column:block.getColumns())
                if(column.getCodec()!=org.apache.parquet.hadoop.metadata.CompressionCodecName.UNCOMPRESSED
                        &&column.getCodec()!=org.apache.parquet.hadoop.metadata.CompressionCodecName.GZIP
                        &&column.getCodec()!=org.apache.parquet.hadoop.metadata.CompressionCodecName.SNAPPY
                        &&column.getCodec()!=org.apache.parquet.hadoop.metadata.CompressionCodecName.ZSTD)
                    throw new UnsupportedOperationException("Initial Parquet codec profile supports UNCOMPRESSED/GZIP/SNAPPY/ZSTD, not "+column.getCodec());
            unchanged();budget.check();metadataBytes=metrics.count(SOURCE_BYTES);
        }catch(IOException e){throw new UncheckedIOException(e);}
    }
    public static ParquetTableSource discover(Path file,QueryBudget budget){return new ParquetTableSource(file,budget);}
    public Map<String,Type> schema(){return schema;}
    public List<String> primaryKey(){return schema.containsKey("id")?List.of("id"):List.of();}
    public long discoveryBytes(){return metadataBytes;}
    private BasicFileAttributes attributes(){try{return Files.readAttributes(file,BasicFileAttributes.class);}catch(IOException e){throw new UncheckedIOException(e);}}
    private void unchanged(){var now=attributes();if(now.size()!=generation.size()||!now.lastModifiedTime().equals(generation.lastModifiedTime())||!Objects.equals(now.fileKey(),generation.fileKey()))throw new IllegalStateException("Parquet generation changed; rediscover the source");}
    private ParquetFileReader openReader(QueryBudget budget,QueryMetrics metrics,boolean reuseFooter) throws IOException {
        budget.check();unchanged();
        var input=new ParquetInput(file,budget,metrics);
        var options=ParquetReadOptions.builder(new PlainParquetConfiguration()).withMaxAllocationInBytes((int)Math.min(Integer.MAX_VALUE,budget.memoryBytes())).build();
        if(reuseFooter) {
            var stream=input.newStream();
            try{return ParquetFileReader.open(input,footer,options,stream);}
            catch(IOException|RuntimeException failure){try{stream.close();}catch(IOException close){failure.addSuppressed(close);}throw failure;}
        }
        // Bound footer parsing before handing metadata to the library.
        try(var stream=input.newStream()) {
            if(input.getLength()<12)throw new IllegalArgumentException("Invalid Parquet length");
            stream.seek(input.getLength()-8);byte[] tail=new byte[8];stream.readFully(tail);
            long length=Integer.toUnsignedLong(java.nio.ByteBuffer.wrap(tail).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt());
            if(tail[4]!='P'||tail[5]!='A'||tail[6]!='R'||tail[7]!='1'||length>input.getLength()-12)throw new IllegalArgumentException("Invalid/unhandled Parquet footer");
            if(length>budget.memoryBytes()/4)throw new IllegalStateException("Parquet footer exceeds metadata budget");
        }
        return ParquetFileReader.open(input,options);
    }
    public Snapshot open(QueryBudget budget) {budget.check();unchanged();return new SnapshotImpl();}
    private final class SnapshotImpl extends AbstractTableSnapshot {
        SnapshotImpl(){super(ParquetTableSource.this.schema);}
        public Optional<DataVersion> dataVersion(){check();unchanged();return Optional.of(DataVersion.snapshot(version()));}
        public Consistency consistency(){return Consistency.FILE_GENERATION_CHECKED;}
        public String version(){return file+":"+generation.fileKey()+":"+generation.size()+":"+generation.lastModifiedTime();}
        public long estimatedRows(){check();return footer.getBlocks().stream().mapToLong(b->b.getRowCount()).sum();}
        public Set<String> indexedColumns() {
            check();var columns=new HashSet<String>();
            for(var block:footer.getBlocks())for(var c:block.getColumns())
                if(c.getStatistics()!=null&&!c.getStatistics().isEmpty())columns.add(c.getPath().toArray()[0]);
            columns.removeIf(c->schema.get(c)==Type.FLOATING||c.contains("."));return Set.copyOf(columns);
        }
        public AccessInfo accessInfo(){return new AccessInfo(indexedColumns(),Set.of(),footer.getBlocks().size());}
        public double estimatedLookupRows(String column){return estimatedRows()/(double)Math.max(1,footer.getBlocks().size());}
        public CloseableIterator<Map<String,GraphValue>> scan(Set<String> columns,Map<String,GraphValue> bindings,QueryBudget budget,QueryMetrics metrics) {
            var output=Set.copyOf(columns);var bound=Map.copyOf(bindings);validate(output,bound);budget.check();unchanged();
            var needed=new HashSet<>(output);needed.addAll(bound.keySet());
            var full=footer.getFileMetaData().getSchema();
            var projection=new MessageType(full.getName(),full.getFields().stream().filter(f->needed.contains(f.getName())).toList());
            var predicate=ParquetColumns.predicate(full,bound);metrics.increment(TABLE_SCANS);
            return track(new SourceCursor<Map<String,GraphValue>>(budget,metrics) {
                ParquetFileReader reader;PageReadStore pages;RecordReader<Group> records;
                long remaining,charged;int group;
                private void releaseGroup(){records=null;try{if(pages!=null)pages.close();}finally{pages=null;metrics.retainedBytes(metrics.retainedBytes()-charged);charged=0;}}
                protected Map<String,GraphValue> fetch() {
                    try {
                        while(true) {
                            budget.check();unchanged();
                            if(remaining==0) {
                                releaseGroup();
                                if(group==footer.getBlocks().size())return null;
                                if(reader==null){reader=openReader(budget,metrics,true);reader.setRequestedSchema(projection);}
                                var block=footer.getBlocks().get(group++);
                                if(predicate!=null&&StatisticsFilter.canDrop(predicate,block.getColumns())) {
                                    reader.skipNextRowGroup();metrics.increment(ROW_GROUPS_SKIPPED);continue;
                                }
                                long bytes=0;
                                for(var c:block.getColumns())if(needed.contains(c.getPath().toArray()[0]))bytes=Math.addExact(bytes,Math.addExact(c.getTotalUncompressedSize(),c.getTotalSize()));
                                if(bytes>budget.memoryBytes()-metrics.retainedBytes())throw new IllegalStateException("Parquet projected row group exceeds query memory budget");
                                metrics.retainedBytes(metrics.retainedBytes()+bytes);charged=bytes;
                                pages=reader.readNextRowGroup();if(pages==null)throw new IllegalStateException("Missing Parquet row group");
                                remaining=pages.getRowCount();metrics.increment(ROW_GROUPS_READ);
                                records=new ColumnIOFactory().getColumnIO(projection).getRecordReader(pages,new GroupRecordConverter(projection));
                                continue;
                            }
                            remaining--;var row=records.read();metrics.increment(TABLE_ROWS);metrics.add(TABLE_VALUES,needed.size());
                            var values=new HashMap<String,GraphValue>();for(String c:needed)values.put(c,ParquetColumns.value(row,c));
                            unchanged();if(!bound.entrySet().stream().allMatch(e->e.getValue().equals(values.get(e.getKey()))))continue;
                            values.keySet().retainAll(output);return Map.copyOf(values);
                        }
                    }catch(IOException e){throw new UncheckedIOException(e);}
                }
                protected void release(){untrack(this);try{releaseGroup();}finally{if(reader!=null)try{reader.close();}catch(IOException e){throw new UncheckedIOException(e);}}}
            });
        }
    }
}
