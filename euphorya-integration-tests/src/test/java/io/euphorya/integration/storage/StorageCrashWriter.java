package io.euphorya.integration.storage;

import io.euphorya.storage.*;
import java.nio.file.Path;

/** Deliberately bypasses all close/shutdown hooks after a synced commit and an uncommitted write. */
public final class StorageCrashWriter {
    public static void main(String[] args) {
        var store=StorageProviders.discover().open(args[0],StorageConfig.local(Path.of(args[1])));
        try(var tx=store.begin(KeyValueStore.Mode.WRITE)){tx.put(new byte[]{1},new byte[]{7});tx.commit();}
        var pending=store.begin(KeyValueStore.Mode.WRITE);pending.put(new byte[]{2},new byte[]{9});
        Runtime.getRuntime().halt(0);
    }
}
