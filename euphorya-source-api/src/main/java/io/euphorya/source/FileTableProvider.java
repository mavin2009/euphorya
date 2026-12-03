package io.euphorya.source;

import java.nio.file.Path;
import java.util.Set;

/** Optional local-file adapters discovered without coupling applications to reader libraries. */
public interface FileTableProvider {
    SourceSpec.Kind kind();
    Set<String> extensions();
    TableSource discover(Path path,long indexBytes,QueryBudget budget);
}
