package io.prism.gateway.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Difficulty classifier for the {@code auto} alias. No model call, sub-millisecond.
 *
 * <p>Step 1, isolate the task: strip quoted passages and keep only sentences that ask
 * for something (contain "?" or start with a question word or an imperative verb).
 * Long prompts that are mostly data (a roster, a log, an email to rewrite) are judged
 * on their instruction, which defeats the long-but-trivial traps.
 *
 * <p>Step 2, score the task: each signal group fires at most once. Hard signals (proofs,
 * estimation, design, trade-offs, comparison, causal "why", algorithms, distributed
 * systems, diagnosis, multi-part output) add; lookup/transform signals subtract. Length
 * adds at most +0.5. A score of at least {@link #THRESHOLD} routes to the complex tier.
 */
public final class DifficultyRouter {

    public static final double THRESHOLD = 2.0;

    public record RouteDecision(String tier, String difficulty, double score, String reason) {}

    private record Signal(Pattern pattern, double weight, String label) {
        static Signal of(String regex, double weight, String label) {
            return new Signal(Pattern.compile(regex, Pattern.CASE_INSENSITIVE | Pattern.MULTILINE), weight, label);
        }
    }

    private static final Pattern QUESTION_START = Pattern.compile(
            "^(what|why|how|who|when|where|which|is|are|can|could|does|do|should|would|will)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern IMPERATIVE_START = Pattern.compile(
            "^(prove|disprove|estimate|design|draft|write|explain|compare|recommend|list|give|describe|"
                    + "translate|convert|extract|rewrite|summari[sz]e|implement|create|build|plan|analy[sz]e|"
                    + "evaluate|derive|calculate|compute|find|identify|outline|suggest|propose|refactor|debug|"
                    + "fix|optimi[sz]e|classify|rank|tell|show|define|name|reply|answer|make)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern QUOTED = Pattern.compile("'[^']{20,}'|\"[^\"]{20,}\"|“[^”]{20,}”");
    private static final Pattern SENTENCE_SPLIT = Pattern.compile("(?<=[.?!])\\s+(?=[A-Z])");
    private static final Pattern MULTI_ASK = Pattern.compile(
            "\\b(and|then|including|with)\\s+(explain|justify|show|how|why|include|give)\\b");

    private static final List<Signal> SIGNALS = List.of(
            // hard
            Signal.of("\\b(prove|disprove|proof|derive|formally show)\\b", 3.0, "asks for a proof/derivation"),
            Signal.of("\\b(estimate|show your (reasoning|work)|step[- ]by[- ]step|justif(y|ication)|reason about)\\b",
                    2.0, "requires multi-step reasoning or justification"),
            Signal.of("\\b(design|architect(ure)?|schema)\\b", 2.0, "open-ended design task"),
            Signal.of("\\b(plan|migration|roll ?back|rollout|zero[- ]downtime)\\b", 1.5, "planning with stages/rollback"),
            Signal.of("\\btrade[- ]?offs?\\b", 2.0, "asks for trade-offs"),
            Signal.of("\\b(compare|versus|vs\\.?)\\b", 1.5, "comparison"),
            Signal.of("\\b(recommend|which should|should we)\\b", 1.5, "recommendation/judgment"),
            Signal.of("^why\\b|\\bwhy (can|does|do|is|would|might)\\b", 1.5, "causal 'why' question"),
            Signal.of("\\b(algorithm|o\\([^)]*\\)|time complexity|big[- ]o|dynamic programming)", 2.0,
                    "algorithmic/complexity reasoning"),
            Signal.of("\\b(consistency|quorum|partition|consensus|linearizab|race condition|deadlock|distributed)",
                    1.5, "distributed-systems depth"),
            Signal.of("\\b(most likely causes?|root cause|order of likelihood|how (you|we) would (confirm|verify)|debug|diagnos)",
                    2.0, "diagnosis under uncertainty"),
            Signal.of("\\bexplain (how|what|why)\\b", 1.0, "explanation of a mechanism"),
            Signal.of("\\b(give|list|name) (three|four|five|several|multiple|\\d+)\\b|\\bmechanisms\\b|\\banomal(y|ies)\\b",
                    1.0, "multi-part analytical output"),
            // easy
            Signal.of("\\b(translate|convert|extract|rewrite|rephrase|reformat|spell)\\b", -2.0, "transform/extract task"),
            Signal.of("\\b(one[- ]line|one sentence|single word|in a word|briefly|short)\\b", -1.5, "short-output request"),
            Signal.of("^(who|when|where) (is|was|are)\\b", -1.5, "simple lookup"),
            Signal.of("^what is the (capital|timestamp|date|time|name|value|population)\\b", -1.5, "simple fact lookup"),
            Signal.of("^what does .* (mean|stand for)\\b", -1.5, "definition"),
            Signal.of("^is \\d+ (divisible|prime|even|odd|greater|less)\\b", -1.5, "yes/no arithmetic"));

    private final Map<String, String> tiers;

    public DifficultyRouter(Map<String, String> tiers) {
        this.tiers = tiers;
    }

    public DifficultyRouter() {
        this(Map.of("simple", "fast", "complex", "smart"));
    }

    public static String extractTask(String prompt) {
        String text = QUOTED.matcher(prompt.strip()).replaceAll(" <quoted> ");
        List<String> task = new ArrayList<>();
        for (String s : SENTENCE_SPLIT.split(text)) {
            String t = s.strip();
            if (t.isEmpty()) continue;
            if (t.contains("?") || QUESTION_START.matcher(t).find() || IMPERATIVE_START.matcher(t).find()) {
                task.add(t);
            }
        }
        return task.isEmpty() ? text : String.join(" ", task);
    }

    public RouteDecision classify(String prompt) {
        String task = extractTask(prompt);
        String lowered = task.toLowerCase();
        double score = 0;
        List<String> fired = new ArrayList<>();
        for (Signal s : SIGNALS) {
            if (s.pattern().matcher(lowered).find()) {
                score += s.weight();
                fired.add(s.label() + " (" + signed(s.weight()) + ")");
            }
        }
        int words = wordCount(task);
        if (words > 40) {
            score += 0.5;
            fired.add("long task text (+0.5)");
        }
        Matcher m = MULTI_ASK.matcher(lowered);
        if (m.find()) {
            score += 0.5;
            fired.add("multiple asks (+0.5)");
        }
        String difficulty = score >= THRESHOLD ? "complex" : "simple";
        String trimmed = task.equals(prompt.strip()) ? ""
                : "; classified on task text (" + words + " of " + wordCount(prompt) + " words)";
        String reason = difficulty + ": score " + String.format("%.1f", score) + " vs threshold " + THRESHOLD
                + (fired.isEmpty() ? " - no difficulty signals" : " - " + String.join(", ", fired)) + trimmed;
        return new RouteDecision(tiers.get(difficulty), difficulty, Math.round(score * 100) / 100.0, reason);
    }

    /** The naive baseline the eval set is designed to beat. */
    public static String lengthBaseline(String prompt) {
        return wordCount(prompt) > 25 ? "smart" : "fast";
    }

    /** Route on the last user message, truncated to 2,000 chars for latency. */
    public static String promptForRouting(List<Map<String, Object>> messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            if ("user".equals(messages.get(i).get("role"))) {
                String c = String.valueOf(messages.get(i).getOrDefault("content", ""));
                return c.length() > 2000 ? c.substring(0, 2000) : c;
            }
        }
        return "";
    }

    private static int wordCount(String s) {
        String t = s.strip();
        return t.isEmpty() ? 0 : t.split("\\s+").length;
    }

    private static String signed(double w) {
        return (w == Math.rint(w)) ? String.format("%+d", (long) w) : String.format("%+.1f", w);
    }
}
