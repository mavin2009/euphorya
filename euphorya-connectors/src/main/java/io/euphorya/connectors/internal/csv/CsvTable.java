package io.euphorya.connectors.internal.csv;
import io.euphorya.connectors.internal.shared.TableSnapshotBase;
import io.euphorya.source.support.SourceCursor;
import io.euphorya.connectors.*;

import io.euphorya.source.*;
import io.euphorya.model.*;
import org.apache.commons.csv.*;
import java.nio.file.*;
import java.util.*;
import java.io.*;
import static io.euphorya.source.QueryMetrics.Counter.*;

/** Snapshot-scoped file reader; optional indexes are built once and discarded on close. */
final class CsvTable implements TableSource {
    private final Path file;
    private final Map<String, Type> schema;
    private final Set<String> indexed;
    private final long indexBytes;
    private final List<String> keys;
    private final CsvProfile profile;
    CsvTable(Path file,CsvProfile profile,long indexBytes) {
        this(file,profile.schema(),Set.of(),indexBytes,profile.schema().containsKey("id")?List.of("id"):List.of(),profile);
    }

    CsvTable(Path file, Map<String, Type> schema, Set<String> indexed, long indexBytes, List<String> keys) {
        this(file,schema,indexed,indexBytes,keys,null);
    }
    private CsvTable(Path file, Map<String, Type> schema, Set<String> indexed, long indexBytes, List<String> keys,CsvProfile profile) {
        this.profile=profile;
        this.file = file.toAbsolutePath().normalize(); this.schema = Map.copyOf(schema);
        this.indexed = Set.copyOf(indexed); this.indexBytes = indexBytes; this.keys = List.copyOf(keys);
        if (!schema.keySet().containsAll(indexed) || !schema.keySet().containsAll(keys))
            throw new IllegalArgumentException("Unknown index/identity column");
        if (!indexed.isEmpty() && indexBytes <= 0) throw new IllegalArgumentException("Positive index budget required");
    }
    public Map<String, Type> schema() { return schema; }
    public List<String> primaryKey() { return keys; }
    public long discoveryRows() { return profile==null?0:profile.rows(); }
    public long discoveryBytes() { return profile==null?0:profile.generation().size(); }
    public Snapshot open(QueryBudget budget) {
        budget.check(); if(profile!=null)CsvFiles.unchanged(file,profile.generation());
        var pinned = profile==null?CsvFiles.attributes(file):profile.generation();
        return new TableSnapshotBase(schema) {
            final CsvAdaptiveIndexes adaptive=profile==null?null:new CsvAdaptiveIndexes(indexBytes);
            final CsvOffsetIndex index;
            final IndexInfo info;
            final String[] headers;
            {
                // Plain readers retain lazy opening. Indexed readers pay one explicit source-open build.
                CsvOffsetIndex building = null; String[] names = profile==null?null:profile.headers();
                if (!indexed.isEmpty()) {
                    building = new CsvOffsetIndex(indexed, indexBytes);
                    try (var parser = CsvFiles.open(file, 0, null, true)) {
                        checkHeader(parser); names = parser.getHeaderNames().toArray(String[]::new);
                        if (building.info().state() != IndexInfo.State.BUDGET_FALLBACK) {
                            for (var record : parser) {
                                budget.check(); CsvFiles.unchanged(file, pinned); checkRow(record);
                                if (!building.add(record, schema)) break;
                            }
                        }
                        CsvFiles.unchanged(file, pinned); budget.check();
                    } catch (IOException e) { throw new UncheckedIOException(e); }
                }
                index = building; headers = names; info = index == null ? IndexInfo.none() : index.info();
            }
            public Optional<DataVersion> dataVersion() { unchanged(); return Optional.of(DataVersion.snapshot(version())); }
            public Consistency consistency() { return Consistency.FILE_GENERATION_CHECKED; }
            public String version() { return file + ":" + pinned.fileKey() + ":" + pinned.size() + ":" + pinned.lastModifiedTime(); }
            public PlanningVersion planningVersion() {
                check(); return new PlanningVersion(version(), adaptive == null ? 0 : adaptive.revision(), List.of());
            }
            public IndexInfo indexInfo() { check(); return adaptive==null?info:adaptive.info(); }
            public long estimatedRows() { check(); return profile!=null?profile.rows():info.state() == IndexInfo.State.READY ? info.buildRows() : 10_000; }
            public Set<String> lookupColumns() { check();return adaptive==null?indexedColumns():adaptive.eligible(schema.keySet()); }
            public double lookupSetupCost(String column) { check();return adaptive!=null&&!indexedColumns().contains(column)?estimatedRows():0; }
            public double estimatedLookupRows(String column) {
                check();var ndv=indexInfo().distinctValues().get(column);
                if(ndv==null&&profile!=null)ndv=profile.distinctLowerBounds().get(column);
                return estimatedRows()/(double)Math.max(1,ndv==null?1:ndv);
            }
            private void unchanged() { check(); CsvFiles.unchanged(file, pinned); }
            private void checkHeader(CSVParser parser) {
                if (!parser.getHeaderMap().keySet().containsAll(schema.keySet())) throw new IllegalArgumentException("CSV schema/header mismatch");
            }
            private void checkRow(CSVRecord record) {
                if (!record.isConsistent()) throw new IllegalArgumentException("CSV row width differs from header");
            }
            public CloseableIterator<Map<String, GraphValue>> scan(Set<String> columns, Map<String, GraphValue> bindings,
                                                                   QueryBudget budget, QueryMetrics metrics) {
                var output = Set.copyOf(columns); var bound = Map.copyOf(bindings);
                validate(output, bound); budget.check(); unchanged();
                var required = new HashSet<>(output); required.addAll(bound.keySet());
                var offsets = adaptive!=null?adaptive.candidates(bound):index == null ? null : index.candidates(bound);
                metrics.increment(TABLE_SCANS);
                if (offsets != null) metrics.increment(SOURCE_INDEX_LOOKUPS);
                return track(new SourceCursor<Map<String, GraphValue>>(budget, metrics) {
                    CSVParser parser; Iterator<CSVRecord> rows; int candidate;
                    CsvAdaptiveIndexes.Build building;
                    boolean started;
                    private CSVRecord nextRecord() throws IOException {
                        if (offsets != null) {
                            if (candidate == offsets.size()) return null;
                            if (parser != null) parser.close();
                            parser = CsvFiles.open(file, offsets.get(candidate++), headers, false);
                            rows = parser.iterator();
                            if (!rows.hasNext()) throw new IllegalStateException("Missing indexed CSV record");
                            metrics.increment(SOURCE_INDEX_CANDIDATES);
                            return rows.next();
                        }
                        if (parser == null) {
                            if(!started) {started=true;if(adaptive!=null)building=adaptive.begin(bound,metrics);}
                            parser = CsvFiles.open(file, 0, null, building!=null); checkHeader(parser); rows = parser.iterator();
                        }
                        return rows.hasNext() ? rows.next() : null;
                    }
                    protected Map<String, GraphValue> fetch() {
                        try {
                            while (true) {
                                budget.check(); unchanged(); var record = nextRecord();
                                if (record == null) { unchanged(); budget.check();if(building!=null)building.publish();return null; }
                                checkRow(record); metrics.increment(TABLE_ROWS);
                                if(building!=null)building.add(record,schema);
                                var values = new HashMap<String, GraphValue>();
                                for (String column : required) {
                                    String text = record.get(column);
                                    values.put(column, decode(text.equals("\\N") ? null : text, schema.get(column)));
                                }
                                metrics.add(TABLE_VALUES, required.size()); unchanged();
                                if (!bound.entrySet().stream().allMatch(e -> e.getValue().equals(values.get(e.getKey())))) continue;
                                values.keySet().retainAll(output); return Map.copyOf(values);
                            }
                        } catch (IOException e) { throw new UncheckedIOException(e); }
                    }
                    protected void release() { if(building!=null)building.abort();untrack(this); if (parser != null) try { parser.close(); } catch (IOException e) { throw new UncheckedIOException(e); } }
                });
            }
            protected void finish() { if (index != null) index.clear();if(adaptive!=null)adaptive.clear(); }
        };
    }
}
