package io.euphorya.engine;

/** Materialization is optional: reduce the result, close leases, or use ordinary streaming query(). */
public final class MaterializationCapacityException extends IllegalStateException {
    public MaterializationCapacityException(String message) { super(message); }
}
