package io.euphorya.cluster.internal.telemetry;

import java.lang.management.ManagementFactory;
import java.util.concurrent.atomic.*;

/** Fixed-cardinality Prometheus counters and latency buckets. Never label by query or request ID. */
public final class ClusterTelemetry {
    private static final double[] LIMITS={.001,.005,.01,.025,.05,.1,.25,.5,1,2.5,5,10,30,120};
    public final LongAdder requests=new LongAdder(),errors=new LongAdder(),mutations=new LongAdder(),duplicates=new LongAdder(),conflicts=new LongAdder(),
        unknown=new LongAdder(),applyFailures=new LongAdder(),snapshots=new LongAdder(),snapshotBytes=new LongAdder(),restores=new LongAdder(),overloaded=new LongAdder(),leaderChanges=new LongAdder(),snapshotFailures=new LongAdder();
    public enum Phase { READ_FENCE, CONSENSUS_WRITE, APPLY, CHECKPOINT }
    private final Histogram[] phases=java.util.Arrays.stream(Phase.values()).map(p->new Histogram()).toArray(Histogram[]::new);
    private static final class Histogram {
        final LongAdder count=new LongAdder();final DoubleAdder sum=new DoubleAdder();final LongAdder[] buckets=new LongAdder[LIMITS.length];
        Histogram(){for(int i=0;i<buckets.length;i++)buckets[i]=new LongAdder();}
        void add(long nanos){count.increment();double s=nanos/1e9;sum.add(s);for(int i=0;i<LIMITS.length;i++)if(s<=LIMITS[i])buckets[i].increment();}
    }
    public void elapsed(Phase phase,long start){phases[phase.ordinal()].add(System.nanoTime()-start);}
    private final LongAdder[] buckets=new LongAdder[LIMITS.length];
    private final DoubleAdder seconds=new DoubleAdder();
    public ClusterTelemetry(){for(int i=0;i<buckets.length;i++)buckets[i]=new LongAdder();}
    public void request(int status,long nanos){requests.increment();if(status<0||status>=400)errors.increment();double s=nanos/1e9;seconds.add(s);for(int i=0;i<LIMITS.length;i++)if(s<=LIMITS[i])buckets[i].increment();}
    public String render(long applied,long term,boolean leader,boolean healthy,long receiptCount,long freeBytes,int active,long lastSnapshot,long committed){
        var out=new StringBuilder();
        metric(out,"requests_total",requests.sum());metric(out,"errors_total",errors.sum());metric(out,"mutations_applied_total",mutations.sum());
        metric(out,"duplicate_mutations_total",duplicates.sum());metric(out,"mutation_conflicts_total",conflicts.sum());metric(out,"unknown_outcomes_total",unknown.sum());
        metric(out,"apply_failures_total",applyFailures.sum());metric(out,"snapshots_total",snapshots.sum());metric(out,"snapshot_bytes_total",snapshotBytes.sum());
        metric(out,"restores_total",restores.sum());metric(out,"overloaded_total",overloaded.sum());metric(out,"applied_index",applied);metric(out,"term",term);
        metric(out,"leader_changes_total",leaderChanges.sum());
        metric(out,"snapshot_failures_total",snapshotFailures.sum());
        metric(out,"leader",leader?1:0);metric(out,"healthy",healthy?1:0);metric(out,"receipt_count",receiptCount);metric(out,"disk_free_bytes",freeBytes);
        metric(out,"active_sessions",active);metric(out,"snapshot_index",lastSnapshot);metric(out,"commit_index",committed);metric(out,"apply_lag",Math.max(0,committed-applied));
        metric(out,"jvm_heap_used_bytes",ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed());metric(out,"jvm_threads",ManagementFactory.getThreadMXBean().getThreadCount());
        for(int i=0;i<LIMITS.length;i++)out.append("euphorya_cluster_request_seconds_bucket{le=\"").append(LIMITS[i]).append("\"} ").append(buckets[i].sum()).append('\n');
        out.append("euphorya_cluster_request_seconds_bucket{le=\"+Inf\"} ").append(requests.sum()).append('\n');
        metric(out,"request_seconds_sum",seconds.sum());metric(out,"request_seconds_count",requests.sum());
        for(var phase:Phase.values()){
            var h=phases[phase.ordinal()];String label=phase.name().toLowerCase(java.util.Locale.ROOT);
            for(int i=0;i<LIMITS.length;i++)out.append("euphorya_cluster_phase_seconds_bucket{phase=\"").append(label).append("\",le=\"").append(LIMITS[i]).append("\"} ").append(h.buckets[i].sum()).append('\n');
            out.append("euphorya_cluster_phase_seconds_bucket{phase=\"").append(label).append("\",le=\"+Inf\"} ").append(h.count.sum()).append('\n');
            out.append("euphorya_cluster_phase_seconds_count{phase=\"").append(label).append("\"} ").append(h.count.sum()).append('\n');
            out.append("euphorya_cluster_phase_seconds_sum{phase=\"").append(label).append("\"} ").append(h.sum.sum()).append('\n');
        }
        return out.toString();
    }
    private static void metric(StringBuilder out,String name,Number value){out.append("euphorya_cluster_").append(name).append(' ').append(value).append('\n');}
}
