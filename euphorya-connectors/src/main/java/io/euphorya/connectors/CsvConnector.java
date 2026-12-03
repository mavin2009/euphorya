package io.euphorya.connectors;
import io.euphorya.connectors.internal.csv.CsvTables;

import io.euphorya.source.*;
import java.nio.file.*;
import java.util.*;
import java.io.*;

/** RFC4180 UTF-8 tables. Literal \N is null; empty text remains empty. */
public final class CsvConnector extends ConnectorStub {
    @Override public SourceSpec.Kind kind() { return SourceSpec.Kind.CSV; }
    /** Header-only discovery preserves lexical values as TEXT; no lossy sample-based type guessing. */
    public TableSource table(Path path) { return CsvTables.discovered(path, false, 0); }
    /** Automatic id-column convention plus a bounded key/offset index, built once per snapshot. */
    public TableSource indexedTable(Path path, long indexBytes) { return CsvTables.discovered(path, true, indexBytes); }
    /** Validated type discovery plus lazy, query-driven equality indexes on any column.
     * Identity columns named id or *_id retain their lexical representation.
     */
    public TableSource automaticTable(Path path, long indexBytes, QueryBudget budget) {
        return CsvTables.automatic(path,indexBytes,budget);
    }
    public TableSource table(Path path, Map<String, TableSource.Type> schema) {
        return CsvTables.declared(path,schema,Set.of(),0);
    }
    public TableSource indexedTable(Path path, Map<String, TableSource.Type> schema, Set<String> columns, long indexBytes) {
        return CsvTables.declared(path,schema,columns,indexBytes);
    }
}
