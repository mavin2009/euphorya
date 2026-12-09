package io.euphorya.server;

/** Public service boundary for admission, conflict and unresolved mutation outcomes. */
public final class ServiceFailure extends RuntimeException {
    private final int status;
    public ServiceFailure(int status, String message) {
        super(message);
        if (status < 400 || status > 599) throw new IllegalArgumentException("HTTP error status required");
        this.status = status;
    }
    public int status() { return status; }
}
