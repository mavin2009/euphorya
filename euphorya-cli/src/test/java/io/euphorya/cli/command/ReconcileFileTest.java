package io.euphorya.cli.command;

import io.euphorya.cli.Main;
import io.euphorya.rdf.io.RdfDocuments;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ReconcileFileTest {
    @TempDir Path dir;
    String config(){return """
        entity.namespace=urn:resolved:
        entity.type=urn:Organization
        source.key=id
        source.fields=recipient,provider
        field.recipient.column=recipient
        field.recipient.identifier.registry=registry
        field.provider.column=provider
        field.provider.identifier.registry=registry
        """;}
    @Test void realCliEmitsOneCanonicalEntityAndDistinctAuditableOccurrences()throws Exception {
        var source=dir.resolve("contracts.csv");var config=dir.resolve("resolution.properties");
        String csv="id,recipient,provider,registry\n1,Example Health,Example Hlth,001\n2,EXAMPLE HEALTH LLC,Example Health,001\n";
        Files.writeString(source,csv);Files.writeString(config,config());
        var out=new java.io.ByteArrayOutputStream();var previous=System.out;
        try{System.setOut(new java.io.PrintStream(out));Main.main(new String[]{"reconcile-file",source.toString(),config.toString()});}finally{System.setOut(previous);}
        var graph=RdfDocuments.parse(out.toByteArray(),"ntriples","urn:base:",16L<<20,1000,()->{});
        var links=graph.stream().filter(q->q.predicate().value().equals("urn:euphorya:resolution:entity")).toList();
        assertEquals(4,links.size());assertEquals(1,links.stream().map(q->q.object()).distinct().count());assertEquals(4,links.stream().map(q->q.subject()).distinct().count());
        assertEquals(csv,Files.readString(source));
    }
    @Test void errorsAndUnknownConfigurationNeverEmitAPartialGraph()throws Exception {
        var source=dir.resolve("contracts.csv");var config=dir.resolve("resolution.properties");Files.writeString(source,"id,recipient,provider,registry\n1,Example,Example,001\n");
        for(var suffix:List.of("output-bytes=1\n","field.recipient.identifer.registry=registry\n","max-mentions=1\n")){
            Files.writeString(config,config()+suffix);var out=new java.io.ByteArrayOutputStream();var previous=System.out;
            try{System.setOut(new java.io.PrintStream(out));assertThrows(RuntimeException.class,()->Main.main(new String[]{"reconcile-file",source.toString(),config.toString()}));}
            finally{System.setOut(previous);}assertEquals(0,out.size());
        }
    }
}
