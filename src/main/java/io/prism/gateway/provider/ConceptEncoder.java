package io.prism.gateway.provider;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Offline concept encoding used by {@link ConceptEmbeddingModel} (a documented substitute for a
 * neural embedding model, which the capstone FAQ allows).
 *
 * <ol>
 *   <li>lower-case and expand a few compounds ("two-factor" becomes twofa, "money back" becomes refund),</li>
 *   <li>drop stopwords and question framing ("how do I", "what are the steps to", "if I bought"),</li>
 *   <li>map synonyms onto one concept and lightly stem,</li>
 *   <li>feature-hash each concept into a fixed-size unit vector, so cosine similarity of two
 *       vectors equals the set overlap of their concepts (barring rare hash collisions).</li>
 * </ol>
 * Unknown tokens (including per-run salts) keep their own dimension, so unrelated prompts share
 * almost nothing and the same question in a different run does not collide.
 */
public final class ConceptEncoder {

    public static final int DIMENSIONS = 4096;

    private static final Set<String> STOPWORDS = Set.of(
            "a", "an", "the", "i", "me", "my", "we", "our", "you", "your", "it", "its", "is", "are",
            "am", "was", "were", "be", "been", "do", "does", "did", "to", "of", "on", "in", "for",
            "at", "by", "with", "and", "or", "if", "can", "could", "would", "should", "will", "what",
            "which", "who", "how", "this", "that", "there", "please", "get", "got", "about", "from",
            "any", "some", "so", "just", "tell", "steps", "step", "way", "ways", "instructions",
            "process", "procedure", "go", "going", "need", "want", "possible", "know", "bought",
            "buy", "purchased", "purchase", "policy", "rules");

    private record Phrase(Pattern pattern, String replacement) {}

    private static final List<Phrase> PHRASES = List.of(
            new Phrase(Pattern.compile("\\btwo[\\s-]?factor(\\s+authentication)?\\b"), " twofa "),
            new Phrase(Pattern.compile("\\b2fa\\b|\\bmfa\\b|\\bmulti[\\s-]?factor(\\s+authentication)?\\b"), " twofa "),
            new Phrase(Pattern.compile("\\bmoney\\s+back\\b"), " refund "),
            new Phrase(Pattern.compile("\\blog[\\s-]?in\\b"), " login "),
            new Phrase(Pattern.compile("\\bsign[\\s-]?in\\b"), " login "),
            new Phrase(Pattern.compile("\\bpass\\s?word\\b|\\bpasscode\\b"), " password "));

    private static final Map<String, String> SYNONYMS = Map.ofEntries(
            Map.entry("refunds", "refund"), Map.entry("refunded", "refund"), Map.entry("reimburse", "refund"),
            Map.entry("reimbursement", "refund"), Map.entry("repay", "refund"), Map.entry("cashback", "refund"),
            Map.entry("yearly", "annual"), Map.entry("annually", "annual"), Map.entry("year", "annual"),
            Map.entry("subscription", "plan"), Map.entry("subscriptions", "plan"), Map.entry("plans", "plan"),
            Map.entry("tier", "plan"), Map.entry("resetting", "reset"), Map.entry("change", "reset"),
            Map.entry("recover", "reset"), Map.entry("restore", "reset"), Map.entry("forgot", "reset"),
            Map.entry("forgotten", "reset"), Map.entry("portal", "dashboard"), Map.entry("console", "dashboard"),
            Map.entry("authentication", "auth"));

    private static final Pattern TOKEN = Pattern.compile("[a-z0-9]+");

    private ConceptEncoder() {}

    /** The ordered set of concepts in a text (useful for debugging and tests). */
    public static Set<String> concepts(String text) {
        String t = text.toLowerCase();
        for (Phrase p : PHRASES) t = p.pattern().matcher(t).replaceAll(p.replacement());
        Set<String> out = new LinkedHashSet<>();
        Matcher m = TOKEN.matcher(t);
        while (m.find()) {
            String tok = m.group();
            if (STOPWORDS.contains(tok)) continue;
            tok = SYNONYMS.getOrDefault(tok, tok);
            String stemmed = stem(tok);
            tok = SYNONYMS.getOrDefault(stemmed, stemmed);
            if (STOPWORDS.contains(tok)) continue;
            out.add(tok);
        }
        return out;
    }

    /** Unit-length feature-hashed vector of the text's concepts. */
    public static float[] encode(String text) {
        float[] v = new float[DIMENSIONS];
        for (String c : concepts(text)) v[Math.floorMod(c.hashCode(), DIMENSIONS)] = 1f;
        double norm = 0;
        for (float x : v) norm += x * x;
        if (norm > 0) {
            float inv = (float) (1.0 / Math.sqrt(norm));
            for (int i = 0; i < v.length; i++) v[i] *= inv;
        }
        return v;
    }

    public static double cosine(float[] a, float[] b) {
        if (a.length != b.length) return 0;
        double dot = 0, na = 0, nb = 0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            na += a[i] * a[i];
            nb += b[i] * b[i];
        }
        return (na == 0 || nb == 0) ? 0 : dot / (Math.sqrt(na) * Math.sqrt(nb));
    }

    private static String stem(String w) {
        if (w.length() > 4 && w.endsWith("ies")) return w.substring(0, w.length() - 3) + "y";
        if (w.length() > 3 && w.endsWith("s") && !w.endsWith("ss")) return w.substring(0, w.length() - 1);
        return w;
    }
}
