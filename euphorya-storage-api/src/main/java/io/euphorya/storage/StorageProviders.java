package io.euphorya.storage;

import java.util.*;

/** Immutable explicit selection. No fallback, native initialization, or backend-specific imports. */
public final class StorageProviders {
    private final Map<String, StorageProvider> providers;
    public StorageProviders(Collection<? extends StorageProvider> providers) {
        var registered = new TreeMap<String, StorageProvider>();
        for (var provider : providers) {
            String id = provider.descriptor().id();
            if (registered.putIfAbsent(id, provider) != null) throw new IllegalArgumentException("Duplicate storage provider: " + id);
        }
        this.providers = Collections.unmodifiableMap(registered);
    }
    public static StorageProviders discover() {
        return new StorageProviders(ServiceLoader.load(StorageProvider.class).stream().map(ServiceLoader.Provider::get).toList());
    }
    public List<StorageProvider.Descriptor> available() { return providers.values().stream().map(StorageProvider::descriptor).toList(); }
    public KeyValueStore open(String id, StorageConfig config) {
        var provider = providers.get(Objects.requireNonNull(id));
        if (provider == null) throw new IllegalArgumentException("Storage provider not installed: " + id + "; available: " + providers.keySet());
        return provider.open(Objects.requireNonNull(config));
    }
}
