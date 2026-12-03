package io.euphorya.model;

import java.util.Iterator;

/** Always close, including early termination, cancellation, and failures. */
public interface CloseableIterator<T> extends Iterator<T>, AutoCloseable {
    @Override void close();
}
