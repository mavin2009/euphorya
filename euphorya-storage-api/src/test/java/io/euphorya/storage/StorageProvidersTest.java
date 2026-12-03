package io.euphorya.storage;

import org.junit.jupiter.api.Test;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.jupiter.api.Assertions.*;

class StorageProvidersTest {
    @Test void descriptorsDoNotOpenStoresAndSelectionNeverFallsBack() {
        var opened = new AtomicBoolean();
        StorageProvider provider = new StorageProvider() {
            public Descriptor descriptor() { return new Descriptor("test", "Test", LocationKind.FILE, false); }
            public KeyValueStore open(StorageConfig config) { opened.set(true); throw new StorageException("open failure", null); }
        };
        var registry = new StorageProviders(List.of(provider));
        assertEquals("test", registry.available().getFirst().id()); assertFalse(opened.get());
        assertThrows(IllegalArgumentException.class, () -> registry.open("missing", StorageConfig.local(Path.of("unused"))));
        assertFalse(opened.get());
        assertThrows(StorageException.class, () -> registry.open("test", StorageConfig.local(Path.of("unused"))));
        assertTrue(opened.get());
        assertThrows(IllegalArgumentException.class, () -> new StorageProviders(List.of(provider, provider)));
    }
    @Test void configurationIsValidatedWithoutIo() {
        assertTrue(StorageConfig.local(Path.of("unused")).location().isAbsolute());
        assertThrows(IllegalArgumentException.class, () -> new StorageConfig(Path.of("unused"), 0));
        assertThrows(IllegalArgumentException.class, () -> new StorageProvider.Descriptor("INVALID", "x", StorageProvider.LocationKind.FILE, false));
    }
}
