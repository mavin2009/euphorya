package io.euphorya.storage.rocksdb;

import io.euphorya.storage.*;

/** Lightweight service descriptor; native loading happens only when this backend is opened. */
public final class RocksDbProvider implements StorageProvider {
    public Descriptor descriptor() { return new Descriptor("rocksdb", "Embedded RocksDB through JNI", LocationKind.DIRECTORY, true); }
    public KeyValueStore open(StorageConfig config) { return new RocksDbKeyValueStore(config); }
}
