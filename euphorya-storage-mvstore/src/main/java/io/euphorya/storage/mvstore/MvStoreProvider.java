package io.euphorya.storage.mvstore;

import io.euphorya.storage.*;

public final class MvStoreProvider implements StorageProvider {
    public Descriptor descriptor() { return new Descriptor("mvstore", "Embedded Java MVStore", LocationKind.FILE, false); }
    public KeyValueStore open(StorageConfig config) { return new MvStoreKeyValueStore(config); }
}
