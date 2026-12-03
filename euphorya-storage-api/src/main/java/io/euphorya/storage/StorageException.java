package io.euphorya.storage;

/** Backend I/O failure. A failed commit can have an unknown outcome; do not automatically retry writes. */
public final class StorageException extends RuntimeException {
    public StorageException(String message, Throwable cause) { super(message, cause); }
}
