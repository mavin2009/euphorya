package io.euphorya.rdf.io;

import io.euphorya.model.*;
import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class RdfDocumentsTest {
    private List<Quad> parse(String text, String format) {
        return RdfDocuments.parse(text.getBytes(StandardCharsets.UTF_8),format,"urn:base:",1<<20,100,()->{});
    }
    @Test void supportedFormatsRoundTripTypedAndLanguageLiterals() {
        var quads=parse("<urn:s> <urn:p> \"bonjour\"@fr . <urn:s> <urn:q> 42 .","turtle");
        for(var format:List.of("ntriples","nquads","turtle","trig","rdfxml")) {
            var bytes=RdfDocuments.write(quads,format,1<<20,()->{});
            assertEquals(new HashSet<>(quads),new HashSet<>(RdfDocuments.parse(bytes,format,"urn:base:",1<<20,100,()->{})),format);
        }
    }
    @Test void graphNamesAndBlankNodeScopesSurviveSyntaxConversion() {
        var a=parse("<urn:g> { _:b <urn:p> _:b . }","trig");
        var b=parse("<urn:g> { _:b <urn:p> _:b . }","trig");
        assertEquals(a.getFirst().subject(),a.getFirst().object());
        assertNotEquals(a.getFirst().subject(),b.getFirst().subject());
        assertEquals(Optional.of(new Term.Iri("urn:g")),a.getFirst().graph());
        var output=RdfDocuments.write(List.of(a.getFirst(),b.getFirst()),"nquads",1<<20,()->{});
        assertEquals(2,new HashSet<>(RdfDocuments.parse(output,"nquads","urn:base:",1<<20,100,()->{})).size());
    }
    @Test void malformedDocumentsAndXmlEntitiesAreRejected() {
        assertThrows(IllegalArgumentException.class,()->parse("<urn:s> <urn:p> <urn:o> . broken", "turtle"));
        assertThrows(IllegalArgumentException.class,()->parse("<!DOCTYPE rdf:RDF [<!ENTITY x SYSTEM 'file:///etc/passwd'>]><rdf:RDF xmlns:rdf='http://www.w3.org/1999/02/22-rdf-syntax-ns#'><rdf:Description rdf:about='urn:s'><p xmlns='urn:'>&x;</p></rdf:Description></rdf:RDF>","rdfxml"));
    }
    @Test void parsingAndSerializationRespectBoundsAndCancellation() {
        var bytes="<urn:s> <urn:p> <urn:o> .".getBytes(StandardCharsets.UTF_8);
        assertThrows(RdfDocuments.LimitExceeded.class,()->RdfDocuments.parse(bytes,"turtle","urn:base:",1<<20,0,()->{}));
        assertThrows(RdfDocuments.LimitExceeded.class,()->RdfDocuments.write(parse(new String(bytes,StandardCharsets.UTF_8),"turtle"),"ntriples",4,()->{}));
        assertThrows(IllegalStateException.class,()->RdfDocuments.parse(bytes,"turtle","urn:base:",1<<20,10,()->{throw new IllegalStateException("cancel");}));
    }
}
