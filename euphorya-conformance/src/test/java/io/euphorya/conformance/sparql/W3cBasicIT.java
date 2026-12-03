package io.euphorya.conformance.sparql;
import io.euphorya.conformance.support.Evidence;
import io.euphorya.conformance.support.RdfOracle;

import org.apache.jena.rdf.model.*;
import org.apache.jena.riot.*;
import org.apache.jena.query.*;
import org.junit.jupiter.api.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** Executes EVERY entry in the pinned manifest against the official expected results. */
class W3cBasicIT {
    static final String BASE="http://www.w3.org/2001/sw/DataAccess/tests/data-r2/basic/";
    static final String MF="http://www.w3.org/2001/sw/DataAccess/tests/test-manifest#",QT="http://www.w3.org/2001/sw/DataAccess/tests/test-query#";
    @BeforeAll static void reset() throws Exception{Evidence.reset("w3c-basic");}
    static InputStream resource(String name) {
        var stream=W3cBasicIT.class.getResourceAsStream("/upstream/w3c/"+name);
        if(stream==null)throw new IllegalArgumentException("Missing pinned fixture: "+name);return stream;
    }
    static String name(String uri){assertTrue(uri.startsWith(BASE),"Fixture must remain local");return uri.substring(BASE.length());}
    @TestFactory List<DynamicTest> manifest() throws Exception {
        var manifest=ModelFactory.createDefaultModel();
        try(var stream=resource("manifest.ttl")){RDFParser.create().source(stream).base(BASE+"manifest.ttl").lang(Lang.TURTLE).parse(manifest);}
        try {
            var entries=manifest.getResource(BASE+"manifest.ttl").getRequiredProperty(manifest.createProperty(MF+"entries")).getObject().as(RDFList.class).asJavaList();
            assertEquals(28,entries.size(),"Changing upstream scope requires explicit review");
            var tests=new ArrayList<DynamicTest>();
            for(var entry:entries) {
                var test=entry.asResource();var action=test.getRequiredProperty(manifest.createProperty(MF+"action")).getResource();
                String query=action.getRequiredProperty(manifest.createProperty(QT+"query")).getResource().getURI();
                String data=action.getRequiredProperty(manifest.createProperty(QT+"data")).getResource().getURI();
                String result=test.getRequiredProperty(manifest.createProperty(MF+"result")).getResource().getURI();
                String id=test.getURI();
                tests.add(DynamicTest.dynamicTest(id,()->Evidence.check("w3c-basic",id,()->run(query,data,result))));
            }
            return tests;
        }finally{manifest.close();}
    }
    private void run(String queryUri,String dataUri,String resultUri) throws Exception {
        var model=ModelFactory.createDefaultModel();
        try {
            try(var stream=resource(name(dataUri))){RDFParser.create().source(stream).base(dataUri).lang(Lang.TURTLE).parse(model);}
            String query;try(var stream=resource(name(queryUri))){query=new String(stream.readAllBytes(),StandardCharsets.UTF_8);}
            RdfOracle.Results expected;try(var stream=resource(name(resultUri))){expected=RdfOracle.expected(ResultSetFactory.fromXML(stream));}
            // Also check the reference evaluator agrees with upstream expected results.
            try(var reference=QueryExecutionFactory.create(QueryFactory.create(query,queryUri),model)) {RdfOracle.assertBag(expected,RdfOracle.expected(reference.execSelect()));}
            var engine=RdfOracle.engine(model);
            RdfOracle.assertBag(expected,RdfOracle.actual(engine,query,queryUri,true));
            RdfOracle.assertBag(expected,RdfOracle.actual(engine,query,queryUri,false));
        }finally{model.close();}
    }
}
