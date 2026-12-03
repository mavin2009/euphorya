package io.euphorya.source;

import java.nio.file.Path;
import java.util.*;

/** One-call format selection and validated discovery. No ingestion or background service. */
public final class TableFiles {
    private TableFiles() {}
    public record Discovered(SourceSpec.Kind kind,TableSource table) {}
    public static Discovered discover(Path path,long indexBytes,QueryBudget budget) {
        Objects.requireNonNull(path);budget.check();
        if(indexBytes<=0)throw new IllegalArgumentException("Positive source index budget required");
        String name=path.getFileName().toString().toLowerCase(Locale.ROOT);
        String extension=name.contains(".")?name.substring(name.lastIndexOf('.')+1):"";
        var providers=ServiceLoader.load(FileTableProvider.class).stream().map(ServiceLoader.Provider::get)
                .filter(p->p.extensions().contains(extension)).toList();
        if(providers.isEmpty())throw new UnsupportedOperationException("No file reader for ."+extension+"; add the appropriate optional connector artifact");
        if(providers.size()!=1)throw new IllegalStateException("Ambiguous file reader for ."+extension);
        var provider=providers.getFirst();return new Discovered(provider.kind(),provider.discover(path,indexBytes,budget));
    }
}
