package io.euphorya.source.resolution;

import java.text.Normalizer;
import java.util.*;

/** Domain-independent Unicode/case/separator normalization, never legal-suffix removal. */
public final class EntityNames {
    private EntityNames() {}
    public static String normalize(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
                .replaceAll("[^\\p{L}\\p{N}]+", " ").strip();
    }
    public static Set<String> tokens(String text) {
        var tokens = new LinkedHashSet<String>();
        for (String token : normalize(text).split(" +")) if (!token.isEmpty()) tokens.add(token);
        if (tokens.size() > 64) throw new IllegalArgumentException("Entity name exceeds 64 tokens");
        return tokens;
    }
    /** Evidence score, not a calibrated probability. Bounded Levenshtein over Unicode code points. */
    public static double similarity(String a, String b) {
        int[] left = normalize(a).codePoints().toArray(), right = normalize(b).codePoints().toArray();
        if (left.length == 0 || right.length == 0) return 0;
        var previous = new int[right.length+1]; var next = new int[right.length+1];
        for (int j=0;j<=right.length;j++) previous[j]=j;
        for(int i=1;i<=left.length;i++) {
            next[0]=i;
            for(int j=1;j<=right.length;j++) next[j]=Math.min(Math.min(next[j-1]+1,previous[j]+1),previous[j-1]+(left[i-1]==right[j-1]?0:1));
            var swap=previous;previous=next;next=swap;
        }
        return 1.0-previous[right.length]/(double)Math.max(left.length,right.length);
    }
}
