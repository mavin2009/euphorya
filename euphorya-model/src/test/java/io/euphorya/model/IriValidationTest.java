package io.euphorya.model;

import org.junit.jupiter.api.Test;
import java.net.URI;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class IriValidationTest {
    private void compare(String value){
        boolean expected;
        try{expected=URI.create(value).isAbsolute();}catch(IllegalArgumentException failure){expected=false;}
        boolean actual;
        try{assertEquals(value,new Term.Iri(value).value());actual=true;}catch(IllegalArgumentException failure){actual=false;}
        assertEquals(expected,actual,value);
    }
    @Test void preservesJdkValidationForCommonAndExceptionalForms(){
        for(String value:List.of("", "relative", "1bad://host/a", "x:", "x://", "x:///a", "x://a", "x://a..b/a", "x://123/a",
                "urn:example:term", "https://host:443/a", "https://[::1]/a", "https://host/a%20b", "https://host/%xx",
                "https://host/a b", "https://host/a\nb", "https://host/é", "https://host/a?q=1#f", "https://host/a#b#c",
                "https://host./a", "https://host-/a", "https://user@host/a", "scheme+1.-://host/a:@!$&'()*+,;="))compare(value);
    }
    @Test void matchesJdkAcrossGeneratedPathsAuthoritiesAndMalformedMutations(){
        var random=new Random(19273);String chars="abcXYZ019.-_~/:@!$&'()*+,;=%?#[] \n\t\\é";
        for(int n=0;n<100000;n++){
            var text=new StringBuilder(n%3==0?"custom+v1://host.example/":n%3==1?"https://":"urn:");
            for(int i=0,length=random.nextInt(60);i<length;i++)text.append(chars.charAt(random.nextInt(chars.length())));
            compare(text.toString());
        }
    }
}
