package io.euphorya.storage;

/** Idle compaction scheduling. Slice time is a cooperative target, not a latency guarantee. */
public record MaintenancePolicy(boolean enabled,int idleMillis,int sliceMillis) {
    public MaintenancePolicy {
        if(idleMillis<1||idleMillis>3600000||sliceMillis<1||sliceMillis>1000)throw new IllegalArgumentException("Invalid maintenance policy");
    }
    public static MaintenancePolicy defaults(){return new MaintenancePolicy(true,5000,25);}
}
