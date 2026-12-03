package io.euphorya.storage;

/** Service-provider boundary. Constructing/discovering a provider must not load native libraries or open files. */
public interface StorageProvider {
    enum LocationKind { FILE, DIRECTORY }
    record Descriptor(String id, String description, LocationKind locationKind, boolean nativeCode) {
        public Descriptor {
            if (id == null || !id.matches("[a-z][a-z0-9-]*")) throw new IllegalArgumentException("Stable lowercase provider ID required");
            java.util.Objects.requireNonNull(description); java.util.Objects.requireNonNull(locationKind);
        }
    }
    Descriptor descriptor();
    KeyValueStore open(StorageConfig config);
}
