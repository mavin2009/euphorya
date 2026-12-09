package io.euphorya.cli.command;

import io.euphorya.engine.EuphoryaEngine;
import io.euphorya.federation.*;
import io.euphorya.federation.enrichment.*;
import io.euphorya.model.RdfChange;
import io.euphorya.rdf.store.NativeStores;
import io.euphorya.server.*;
import io.euphorya.source.*;
import io.euphorya.storage.StorageConfig;
import io.euphorya.storage.mvstore.MvStoreProvider;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;

/** Native imported reference graphs plus a live external file. Each request pins its own combined view. */
final class EnrichedSessions {
    private EnrichedSessions(){}
    private static AutoCatalog.Registration registration(ServerConfiguration config,SourceSpec spec,TableSource table){
        return AutoCatalog.builder(config.baseIri(),"default").add(spec,config.sourceRelation(),table,
                config.sourceKeyColumns().isEmpty()?table.primaryKey():config.sourceKeyColumns(),table.foreignKeys()).build();
    }
    static RyaHttpServer.Sessions open(ServerConfiguration config) throws Exception {
        var properties=new Properties();try(var reader=Files.newBufferedReader(Path.of(config.enrichmentFile()))){properties.load(reader);}
        var textLimits=new io.euphorya.text.lucene.LuceneRdfIndex.Limits(
                Double.parseDouble(properties.getProperty("text.ram-buffer-mib","2")),Long.parseLong(properties.getProperty("text.disk-bytes","268435456")));
        properties.remove("text.ram-buffer-mib");properties.remove("text.disk-bytes");
        var plan=EnrichmentPlan.from(properties);
        var startup=new QueryBudget(config.memoryBytes(),0,Instant.now().plusSeconds(config.timeoutSeconds()),()->false);
        var path=Path.of(config.sourceFile()).toAbsolutePath().normalize();
        var discovered=TableFiles.discover(path,config.discoveryBytes(),startup);
        var persistence=config.storePath().isBlank()?null:io.euphorya.storage.StorageProviders.discover().open(config.storeBackend(),new StorageConfig(Path.of(config.storePath()),config.storeCacheMiB(),new io.euphorya.storage.MaintenancePolicy(config.compactionEnabled(),config.compactionIdleMillis(),config.compactionSliceMillis())));
        var store=NativeStores.open(persistence,config.maxQuads(),startup,config.inferenceProfile());
        var spec=new SourceSpec(config.sourceId(),discovered.kind(),path.toUri(),Map.of());
        try(var snapshot=store.snapshot(false,startup)){
            // Validate roles, output-name collisions and row identity before binding an HTTP port.
            registration(config,spec,new EnrichedTable(discovered.table(),snapshot.dataset(),plan));
        }catch(RuntimeException|Error failure){try{store.close();}catch(RuntimeException cleanup){failure.addSuppressed(cleanup);}throw failure;}
        var indexes=new ReferenceIndexes(store,Set.copyOf(plan.labels()),textLimits);
        return new RyaHttpServer.Sessions(){
            public RyaHttpServer.Session open(QueryBudget budget){
                return new RyaHttpServer.Session(){
                    final List<FederatedSession> views=new ArrayList<>();
                    final List<ReferenceIndexes.Lease> leases=new ArrayList<>();
                    RdfGraphStore.Snapshot pinned;boolean mode;
                    public EuphoryaEngine engine(){return engine(false);}
                    public EuphoryaEngine engine(boolean inference){
                        var lease=indexes.acquire(inference,budget);leases.add(lease);var reference=lease.dataset();
                        var registration=registration(config,spec,new EnrichedTable(discovered.table(),reference,plan));
                        var view=registration.open(budget);views.add(view);
                        return new EuphoryaEngine(view.rdf("default",reference),view.graph("default"));
                    }
                    public RdfGraphStore.Snapshot snapshot(boolean inference){
                        if(pinned!=null&&mode!=inference)throw new IllegalStateException("Session already pins another inference mode");
                        if(pinned==null){pinned=store.snapshot(inference,budget);mode=inference;}return pinned;
                    }
                    public RdfGraphStore.MutationResult apply(List<RdfChange> changes){if(pinned!=null){pinned.close();pinned=null;}return store.apply(changes,budget);}
                    public void close(){
                        RuntimeException failure=null;
                        for(var view:views)try{view.close();}catch(RuntimeException e){if(failure==null)failure=e;else failure.addSuppressed(e);}
                        views.clear();for(var lease:leases)try{lease.close();}catch(RuntimeException e){if(failure==null)failure=e;else failure.addSuppressed(e);}
                        leases.clear();if(pinned!=null)try{pinned.close();}catch(RuntimeException e){if(failure==null)failure=e;else failure.addSuppressed(e);}finally{pinned=null;}
                        if(failure!=null)throw failure;
                    }
                };
            }
            public void close(){try{indexes.close();}finally{store.close();}}
        };
    }
}
