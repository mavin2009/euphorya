package io.euphorya.storage;

import java.nio.file.Path;
import java.util.Objects;

/** Cache target, not a process-memory limit. Location shape is declared by the provider. */
public record StorageConfig(Path location, int cacheMiB, MaintenancePolicy maintenance) {
    public StorageConfig(Path location,int cacheMiB){this(location,cacheMiB,MaintenancePolicy.defaults());}
    public StorageConfig {
        Objects.requireNonNull(maintenance);
        location = Objects.requireNonNull(location).toAbsolutePath().normalize();
        if (cacheMiB < 1 || cacheMiB > 4096) throw new IllegalArgumentException("Cache target must be 1..4096 MiB");
    }
    public static StorageConfig local(Path location) { return new StorageConfig(location, 8); }
}
