package io.euphorya.cli.command;

import io.euphorya.server.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class EnrichedServeTest {
    @TempDir Path dir;
    private static HttpResponse<String> send(HttpClient client,RyaHttpServer server,String endpoint,String body,String media) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+server.address().getPort()+"/web.rya/"+endpoint))
                .timeout(Duration.ofSeconds(10)).header("Content-Type",media).POST(HttpRequest.BodyPublishers.ofString(body)).build(),HttpResponse.BodyHandlers.ofString());
    }
    private static String query(HttpClient client,RyaHttpServer server) throws Exception {
        var result=send(client,server,"queryrdf?query.resultformat=json","SELECT ?city ?state ?entity WHERE {?r <urn:euphorya:lake:file/rows/column/city> ?city . ?r <urn:euphorya:lake:file/rows/column/state> ?state . ?r <urn:euphorya:lake:file/rows/column/city_entity> ?entity} ORDER BY ?city","application/sparql-query");
        assertEquals(200,result.statusCode(),result.body());return result.body();
    }
    @Test void importedWikidataEnrichesCityOnlyCsvAndReferenceUpdatesSurviveRestart() throws Exception {
        var csv=dir.resolve("cities.csv");Files.writeString(csv,"city\nCHICAGO\ncity of chicago\nUnknown\n");var bytes=Files.readAllBytes(csv);
        var rules=dir.resolve("enrichment.properties");Files.writeString(rules,"profile=wikidata-us-cities\ncolumn=city\nlanguage=en\n");
        var config=new Properties();config.setProperty("source.file",csv.toString());config.setProperty("source.enrichment-file",rules.toString());
        config.setProperty("store.path",dir.resolve("reference.mv").toString());config.setProperty("server.port","0");
        var settings=ServerConfiguration.from(config);
        String fixture;try(var stream=getClass().getResourceAsStream("/wikidata/chicago-reference.ttl")){fixture=new String(Objects.requireNonNull(stream).readAllBytes(),StandardCharsets.UTF_8);}
        String provenance;try(var stream=getClass().getResourceAsStream("/wikidata/provenance.json")){provenance=new String(Objects.requireNonNull(stream).readAllBytes(),StandardCharsets.UTF_8);}
        String digest=HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(fixture.getBytes(StandardCharsets.UTF_8)));
        assertTrue(provenance.contains("\"sha256\": \""+digest+"\""),"Pinned Wikidata fixture hash must match its provenance");
        try(var client=HttpClient.newHttpClient()){
            try(var server=Serve.start(settings)){
                assertTrue(query(client,server).contains("\"bindings\":[]"));
                var load=send(client,server,"loadrdf",fixture,"text/turtle");assertEquals(204,load.statusCode(),load.body());
                var chain=send(client,server,"queryrdf?query.resultformat=json","SELECT ?name WHERE {?r <urn:euphorya:lake:file/rows/column/city_entity> ?city . ?city <http://www.wikidata.org/prop/direct/P131> ?county . ?county <http://www.wikidata.org/prop/direct/P131> ?state . ?state <http://www.w3.org/2000/01/rdf-schema#label> ?name}","application/sparql-query");
                assertEquals(200,chain.statusCode(),chain.body());assertEquals(2,chain.body().split("Illinois",-1).length-1);
                var result=query(client,server);assertTrue(result.contains("\"value\":\"Illinois\""));assertTrue(result.contains("\"value\":\"CHICAGO\""));
                assertTrue(result.contains("\"value\":\"city of chicago\""));assertTrue(result.contains("\"value\":\"http://www.wikidata.org/entity/Q1297\""));
                assertFalse(result.contains("\"value\":\"Unknown\""));
                var update=send(client,server,"update","PREFIX rdfs:<http://www.w3.org/2000/01/rdf-schema#> DELETE DATA {<http://www.wikidata.org/entity/Q1204> rdfs:label 'Illinois'@en}; INSERT DATA {<http://www.wikidata.org/entity/Q1204> rdfs:label 'Illinois revised'@en}","application/sparql-update");
                assertEquals(204,update.statusCode(),update.body());assertTrue(query(client,server).contains("\"value\":\"Illinois revised\""));
                var remove=send(client,server,"update","DELETE DATA {<http://www.wikidata.org/entity/Q108418> <http://www.wikidata.org/prop/direct/P131> <http://www.wikidata.org/entity/Q1204>}","application/sparql-update");
                assertEquals(204,remove.statusCode());assertTrue(query(client,server).contains("\"bindings\":[]"));
                assertEquals(204,send(client,server,"update","INSERT DATA {<http://www.wikidata.org/entity/Q108418> <http://www.wikidata.org/prop/direct/P131> <http://www.wikidata.org/entity/Q1204>}","application/sparql-update").statusCode());
            }
            try(var server=Serve.start(settings)){assertTrue(query(client,server).contains("\"value\":\"Illinois revised\""));}
        }
        assertArrayEquals(bytes,Files.readAllBytes(csv));
    }
    @Test void invalidEnrichmentMetadataFailsBeforeBinding() throws Exception {
        var csv=dir.resolve("cities.csv");Files.writeString(csv,"city,state\nChicago,Existing\n");
        var rules=dir.resolve("enrichment.properties");Files.writeString(rules,"profile=wikidata-us-cities\n");
        var config=new Properties();config.setProperty("source.file",csv.toString());config.setProperty("source.enrichment-file",rules.toString());config.setProperty("server.port","0");
        assertThrows(IllegalArgumentException.class,()->Serve.start(ServerConfiguration.from(config)));
        var invalid=new Properties();invalid.setProperty("source.enrichment-file",rules.toString());
        assertThrows(IllegalArgumentException.class,()->ServerConfiguration.from(invalid));
    }
}
