package io.euphorya.cli.command;

import io.euphorya.server.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class NativeHttpTest {
    @TempDir Path dir;
    private static final String TRIPLE="<urn:s> <urn:p> <urn:o> .";
    private static String encode(String text){return URLEncoder.encode(text,StandardCharsets.UTF_8);}
    private static final class Fixture implements AutoCloseable {
        final RyaHttpServer server;final HttpClient client=HttpClient.newHttpClient();
        Fixture(String...settings) throws Exception {
            var p=new Properties();p.setProperty("server.port","0");
            for(int i=0;i<settings.length;i+=2)p.setProperty(settings[i],settings[i+1]);
            server=Serve.start(ServerConfiguration.from(p));
        }
        HttpResponse<String> request(String method,String path,String type,String text) throws Exception {
            var builder=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+server.address().getPort()+"/web.rya"+path)).timeout(Duration.ofSeconds(5));
            if(type!=null)builder.header("Content-Type",type);
            return client.send(builder.method(method,HttpRequest.BodyPublishers.ofString(text)).build(),HttpResponse.BodyHandlers.ofString());
        }
        HttpResponse<String> get(String path) throws Exception{return request("GET",path,null,"");}
        HttpResponse<String> query(String pattern,boolean infer) throws Exception {
            return get("/queryrdf?query="+encode("SELECT ?s WHERE {"+pattern+"}")+"&query.resultformat=json&query.infer="+infer);
        }
        public void close(){server.close();client.close();}
    }
    @Test void constructUsesNamedGraphInferenceAndDoesNotWriteItsOutput() throws Exception {
        try (var f = new Fixture("inference.profile", "owl2-rl-core")) {
            String data = "PREFIX owl:<http://www.w3.org/2002/07/owl#> INSERT DATA {GRAPH <urn:g> {<urn:p> a owl:SymmetricProperty . <urn:a> <urn:p> <urn:b>}}";
            assertEquals(204, f.request("POST", "/update", "application/sparql-update", data).statusCode());
            String query = "CONSTRUCT {?s <urn:reversed> ?o} WHERE {GRAPH <urn:g> {?s <urn:p> ?o FILTER(?s = <urn:b>)}}";
            String path = "/queryrdf?query=" + encode(query) + "&query.infer=";
            assertEquals("", f.get(path + "false").body());
            var response = f.get(path + "true"); assertEquals(200, response.statusCode(), response.body());
            assertTrue(response.body().contains("<urn:b> <urn:reversed> <urn:a>"));
            var stored = f.get("/statements?graph=urn:g"); assertEquals(200, stored.statusCode());
            assertFalse(stored.body().contains("urn:reversed"));
            assertEquals("", f.get("/statements?default").body());
        }
    }
    @Test void askReturnsBooleanJsonAndXmlIncludingEmptyPatterns() throws Exception {
        try(var f=new Fixture()){
            for(String format:List.of("json","xml")){
                var absent=f.get("/queryrdf?query="+encode("ASK {?s ?p ?o}")+"&query.resultformat="+format);
                assertEquals(200,absent.statusCode());
                assertTrue(absent.body().contains(format.equals("json")?"\"boolean\":false":"<boolean>false</boolean>"));
                var unit=f.get("/queryrdf?query="+encode("ASK {}")+"&query.resultformat="+format);
                assertEquals(200,unit.statusCode());
                assertTrue(unit.body().contains(format.equals("json")?"\"boolean\":true":"<boolean>true</boolean>"));
            }
        }
    }
    @Test void owlCoreInferenceRetractsAndReportsInconsistency() throws Exception {
        try(var f=new Fixture("inference.profile","owl2-rl-core")){
            String prefix="PREFIX owl:<http://www.w3.org/2002/07/owl#> ";
            String schema="<urn:p> a owl:SymmetricProperty . <urn:a> <urn:p> <urn:b> .";
            assertEquals(204,f.request("POST","/update","application/sparql-update",prefix+"INSERT DATA {"+schema+"}").statusCode());
            String ask="/queryrdf?query="+encode("ASK {<urn:b> <urn:p> <urn:a>}")+"&query.resultformat=json&query.infer=";
            assertTrue(f.get(ask+"true").body().contains("\"boolean\":true"));
            assertTrue(f.get(ask+"false").body().contains("\"boolean\":false"));
            assertEquals(204,f.request("POST","/update","application/sparql-update",prefix+"DELETE DATA {<urn:p> a owl:SymmetricProperty}").statusCode());
            assertTrue(f.get(ask+"true").body().contains("\"boolean\":false"));
            assertEquals(204,f.request("POST","/update","application/sparql-update",prefix+"INSERT DATA {<urn:a> owl:sameAs <urn:b>; owl:differentFrom <urn:b>}").statusCode());
            assertEquals(422,f.get(ask+"true").statusCode());
            assertEquals(200,f.get(ask+"false").statusCode());
        }
    }
    @Test void graphTransfersCreateCopyAddAndMoveWithoutChangingBlankNodeIdentity() throws Exception {
        try(var f=new Fixture()){
            assertEquals(204,f.request("POST","/update","application/sparql-update",
                    "CREATE GRAPH <urn:g>; INSERT DATA {GRAPH <urn:g> {_:x <urn:p> <urn:o>}}; COPY GRAPH <urn:g> TO DEFAULT; ADD DEFAULT TO GRAPH <urn:copy>; MOVE GRAPH <urn:copy> TO GRAPH <urn:moved>").statusCode());
            assertEquals(404,f.get("/statements?graph=urn:copy").statusCode());
            assertEquals(200,f.get("/statements?graph=urn:moved").statusCode());
            var response=f.get("/queryrdf?query="+encode("ASK {?s <urn:p> <urn:o> GRAPH <urn:moved> {?s <urn:p> <urn:o>}}")+"&query.resultformat=json");
            assertEquals(200,response.statusCode());assertTrue(response.body().contains("\"boolean\":true"));
            assertEquals(409,f.request("POST","/update","application/sparql-update","CREATE GRAPH <urn:g>").statusCode());
            assertEquals(204,f.request("POST","/update","application/sparql-update","CREATE SILENT GRAPH <urn:g>; COPY SILENT GRAPH <urn:missing> TO DEFAULT").statusCode());
            assertEquals(204,f.request("POST","/update","application/sparql-update","COPY DEFAULT TO DEFAULT; MOVE GRAPH <urn:g> TO GRAPH <urn:g>").statusCode());
        }
    }
    @Test void failedGraphTransferRollsBackWholeRequestAndPreservesDestination() throws Exception {
        try(var f=new Fixture()){
            assertEquals(204,f.request("POST","/update","application/sparql-update","INSERT DATA {"+TRIPLE+"}").statusCode());
            assertEquals(404,f.request("POST","/update","application/sparql-update",
                    "INSERT DATA {<urn:new> <urn:p> <urn:o>}; COPY GRAPH <urn:missing> TO DEFAULT").statusCode());
            assertFalse(f.query("?s <urn:p> <urn:o>",false).body().contains("urn:new"));
            assertTrue(f.get("/statements?default").body().contains(TRIPLE));
        }
    }
    @Test void graphTransfersAndEmptyGraphMetadataSurviveRestart() throws Exception {
        String path=dir.resolve("transfers.mv.db").toString();
        try(var f=new Fixture("store.path",path)){
            assertEquals(204,f.request("POST","/update","application/sparql-update",
                    "CREATE GRAPH <urn:empty>; INSERT DATA {"+TRIPLE+"}; MOVE DEFAULT TO GRAPH <urn:archive>").statusCode());
        }
        try(var f=new Fixture("store.path",path)){
            assertEquals(200,f.get("/statements?graph=urn:empty").statusCode());
            assertEquals("",f.get("/statements?default").body());
            assertTrue(f.get("/statements?graph=urn:archive").body().contains(TRIPLE));
        }
    }
    @Test void clearRetainsNamedGraphWhileDropRemovesIt() throws Exception {
        try(var f=new Fixture()){
            assertEquals(204,f.request("POST","/update","application/sparql-update",
                    "PREFIX x:<urn:> INSERT DATA {GRAPH x:g {x:s x:p x:o}}; CLEAR GRAPH x:g").statusCode());
            assertEquals(200,f.get("/statements?graph=urn:g").statusCode());
            assertEquals("",f.get("/statements?graph=urn:g").body());
            assertEquals(204,f.request("POST","/update","application/sparql-update","DROP GRAPH <urn:g>").statusCode());
            assertEquals(404,f.get("/statements?graph=urn:g").statusCode());
            assertEquals(404,f.request("POST","/update","application/sparql-update","CLEAR GRAPH <urn:g>").statusCode());
            assertEquals(204,f.request("POST","/update","application/sparql-update","CLEAR SILENT GRAPH <urn:g>; DROP SILENT GRAPH <urn:g>").statusCode());
        }
    }
    @Test void namedAndAllGraphScopesPreserveDefaultGraphIdentity() throws Exception {
        try(var f=new Fixture()){
            String seed="INSERT DATA {"+TRIPLE+" GRAPH <urn:g> {"+TRIPLE+"}}";
            assertEquals(204,f.request("POST","/update","application/sparql-update",seed+"; CLEAR NAMED").statusCode());
            assertTrue(f.get("/statements?default").body().contains(TRIPLE));
            assertEquals("",f.get("/statements?graph=urn:g").body());
            assertEquals(204,f.request("POST","/update","application/sparql-update","DROP NAMED").statusCode());
            assertEquals(404,f.get("/statements?graph=urn:g").statusCode());
            assertTrue(f.get("/statements?default").body().contains(TRIPLE));
            assertEquals(204,f.request("POST","/update","application/sparql-update",seed+"; CLEAR ALL").statusCode());
            assertEquals(200,f.get("/statements?graph=urn:g").statusCode());
            assertEquals("",f.get("/statements?default").body());
            assertEquals(204,f.request("POST","/update","application/sparql-update","DROP ALL").statusCode());
            assertEquals(404,f.get("/statements?graph=urn:g").statusCode());
            assertEquals(200,f.get("/statements?default").statusCode());
        }
    }
    @Test void loadReadInsertAndDeleteWorkAcrossRequests() throws Exception {
        try(var f=new Fixture()) {
            assertEquals(204,f.request("POST","/loadrdf?format=turtle","text/turtle",TRIPLE).statusCode());
            var query=f.query("?s <urn:p> <urn:o>",false);assertEquals(200,query.statusCode());assertTrue(query.body().contains("urn:s"));
            assertTrue(f.get("/statements?default").body().contains(TRIPLE));
            assertEquals(204,f.request("POST","/update","application/sparql-update","INSERT DATA {<urn:b> <urn:p> <urn:o>}").statusCode());
            assertTrue(f.query("?s <urn:p> <urn:o>",false).body().contains("urn:b"));
            assertEquals(204,f.request("POST","/queryrdf","application/x-www-form-urlencoded","query="+encode("DELETE DATA {<urn:b> <urn:p> <urn:o>}")).statusCode());
            assertFalse(f.query("?s <urn:p> <urn:o>",false).body().contains("urn:b"));
        }
    }
    @Test void namedGraphLifecycleIncludesEmptyGraphsAndDefaultIsolation() throws Exception {
        try(var f=new Fixture()) {
            String path="/statements?graph=urn:g";
            assertEquals(404,f.get(path).statusCode());
            assertEquals(201,f.request("PUT",path,"text/turtle",TRIPLE).statusCode());
            assertTrue(f.get(path).body().contains(TRIPLE));assertEquals("",f.get("/statements?default").body());
            assertEquals(200,f.request("HEAD",path,null,"").statusCode());
            assertEquals(204,f.request("PUT",path,"text/turtle","").statusCode());assertEquals(200,f.get(path).statusCode());assertEquals("",f.get(path).body());
            assertEquals(204,f.request("POST","/loadrdf?format=turtle&graph=urn:g",null,TRIPLE).statusCode());
            assertTrue(f.query("GRAPH <urn:g> {?s <urn:p> <urn:o>}",false).body().contains("urn:s"));
            assertEquals(204,f.request("DELETE",path,null,"").statusCode());assertEquals(404,f.get(path).statusCode());
            assertEquals(404,f.request("DELETE",path,null,"").statusCode());
            assertEquals(204,f.request("DELETE","/statements?default",null,"").statusCode());assertEquals(200,f.get("/statements?default").statusCode());
        }
    }
    @Test void invalidAndUnsupportedBatchesDoNotPartiallyWrite() throws Exception {
        try(var f=new Fixture()) {
            assertEquals(400,f.request("POST","/loadrdf","text/turtle",TRIPLE+" broken").statusCode());
            assertEquals(501,f.request("POST","/update","application/sparql-update","INSERT DATA {"+TRIPLE+"}; DELETE WHERE {?s ?p ?o}").statusCode());
            assertEquals(405,f.get("/queryrdf?query="+encode("INSERT DATA {"+TRIPLE+"}")).statusCode());
            assertEquals(400,f.request("POST","/update","application/sparql-update","INSERT DATA {"+TRIPLE+"}; broken").statusCode());
            assertEquals("",f.get("/statements?default").body());
            assertEquals(400,f.get("/statements?default&graph=urn:g").statusCode());
        }
    }
    @Test void inferenceIsOptInAndDeletionRetractsDerivedResults() throws Exception {
        String r="http://www.w3.org/2000/01/rdf-schema#",type="http://www.w3.org/1999/02/22-rdf-syntax-ns#type";
        String schema="<urn:A> <"+r+"subClassOf> <urn:B> .";
        try(var f=new Fixture()) {
            assertEquals(204,f.request("POST","/loadrdf","text/turtle",schema+"<urn:x> <"+type+"> <urn:A> .").statusCode());
            String pattern="?s a <urn:B>";
            assertFalse(f.query(pattern,false).body().contains("urn:x"));
            var inferred=f.query(pattern,true);assertEquals(200,inferred.statusCode());assertTrue(inferred.body().contains("urn:x"));
            assertTrue(f.get("/statements?default&query.infer=true").body().contains("<urn:x> <"+type+"> <urn:B>"));
            assertEquals(204,f.request("POST","/update","application/x-www-form-urlencoded","update="+encode("DELETE DATA {"+schema+"}")).statusCode());
            assertFalse(f.query(pattern,true).body().contains("urn:x"));
        }
    }
    @Test void persistentNativeStoreSurvivesServerRestart() throws Exception {
        String path=dir.resolve("server.mv").toString();
        try(var f=new Fixture("store.path",path)){assertEquals(204,f.request("POST","/loadrdf","application/n-triples",TRIPLE).statusCode());}
        try(var f=new Fixture("store.path",path)){assertTrue(f.get("/statements?default").body().contains(TRIPLE));}
    }
    @Test void disabledFeaturesAndExternalSourcesRejectWrites() throws Exception {
        try(var f=new Fixture("store.writes-enabled","false","inference.enabled","false")) {
            assertEquals(403,f.request("POST","/loadrdf","text/turtle",TRIPLE).statusCode());
            assertEquals(403,f.request("POST","/update","application/sparql-update","INSERT DATA {}").statusCode());
            assertEquals(403,f.request("DELETE","/statements?default",null,"").statusCode());
            assertEquals(501,f.query("?s ?p ?o",true).statusCode());
        }
        var file=dir.resolve("source.csv");Files.writeString(file,"id,name\n1,Ada\n");
        try(var f=new Fixture("source.file",file.toString())) {
            assertEquals(501,f.request("POST","/loadrdf","text/turtle",TRIPLE).statusCode());
            assertEquals(501,f.request("POST","/update","application/sparql-update","INSERT DATA {"+TRIPLE+"}").statusCode());
            assertEquals(501,f.query("?s ?p ?o",true).statusCode());
            assertEquals("id,name\n1,Ada\n",Files.readString(file));
        }
    }
    @Test void documentLimitsAndGraphResponseLimitsFailWithoutPartialSuccess() throws Exception {
        try(var f=new Fixture("server.max-request-bytes","32")) {
            assertEquals(413,f.request("POST","/loadrdf","text/turtle",TRIPLE.repeat(3)).statusCode());
            assertEquals("",f.get("/statements?default").body());
        }
        try(var f=new Fixture("server.max-response-bytes","8")) {
            assertEquals(204,f.request("POST","/loadrdf","text/turtle",TRIPLE).statusCode());
            assertEquals(507,f.get("/statements?default").statusCode());
        }
    }
    @Test void graphSerializationNegotiatesFormatsAndXmlLoadsUseLegacyDefault() throws Exception {
        try(var f=new Fixture()) {
            String xml="<rdf:RDF xmlns:rdf='http://www.w3.org/1999/02/22-rdf-syntax-ns#' xmlns:u='urn:'><rdf:Description rdf:about='urn:s'><u:p rdf:resource='urn:o'/></rdf:Description></rdf:RDF>";
            assertEquals(204,f.request("POST","/loadrdf",null,xml).statusCode());
            var turtle=f.get("/statements?default&format=turtle");assertEquals(200,turtle.statusCode());
            assertTrue(turtle.headers().firstValue("Content-Type").orElseThrow().startsWith("text/turtle"));
            var uri=URI.create("http://127.0.0.1:"+f.server.address().getPort()+"/web.rya/statements?default");
            for(String accept:List.of("application/rdf+xml","image/png","*/*;q=0")) {
                var request=HttpRequest.newBuilder(uri).header("Accept",accept).timeout(Duration.ofSeconds(5)).GET().build();
                var response=f.client.send(request,HttpResponse.BodyHandlers.ofString());
                assertEquals(accept.equals("application/rdf+xml")?200:406,response.statusCode());
            }
            assertEquals(415,f.request("POST","/loadrdf","image/png",TRIPLE).statusCode());
        }
    }
    @Test void storeCapacityAndInferenceLimitsReturn507AndPreserveAssertions() throws Exception {
        try(var f=new Fixture("store.max-quads","1")) {
            assertEquals(204,f.request("POST","/loadrdf","text/turtle",TRIPLE).statusCode());
            assertEquals(507,f.request("POST","/loadrdf","text/turtle","<urn:b> <urn:p> <urn:o> .").statusCode());
            assertEquals(TRIPLE+"\n",f.get("/statements?default").body());
        }
    }
}
