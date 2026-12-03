package io.euphorya.engine;

import java.util.concurrent.RejectedExecutionException;

/** The engine's bounded compilation queue is full; callers may retry with their own backoff. */
public final class PreparationOverloadedException extends RejectedExecutionException {
    public PreparationOverloadedException() { super("Query preparation capacity exhausted"); }
}
