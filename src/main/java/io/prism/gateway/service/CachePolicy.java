package io.prism.gateway.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Which requests may use the semantic cache, and how they are keyed.
 *
 * <p>Single-turn only: one user message plus an optional system prompt. The system prompt must
 * match exactly (its hash is part of the scope); the user message is matched semantically.
 * Multi-turn conversations bypass the cache, because a follow-up such as "what happens when
 * it's exhausted?" means nothing without its history. Time-sensitive prompts bypass it too.
 */
public final class CachePolicy {

    public record Eligibility(boolean eligible, String text, String reason) {}

    private static final Pattern TIME_SENSITIVE = Pattern.compile(
            "\\b(current|currently|right now|today|tonight|latest|live|status of|at the moment|this (minute|hour))\\b",
            Pattern.CASE_INSENSITIVE);

    private CachePolicy() {}

    public static Eligibility check(List<Map<String, Object>> messages) {
        long users = messages.stream().filter(m -> "user".equals(m.get("role"))).count();
        boolean others = messages.stream()
                .anyMatch(m -> !"user".equals(m.get("role")) && !"system".equals(m.get("role")));
        if (users != 1 || others) return new Eligibility(false, "", "multi-turn conversation");
        String text = messages.stream().filter(m -> "user".equals(m.get("role")))
                .map(m -> String.valueOf(m.getOrDefault("content", ""))).findFirst().orElse("");
        if (TIME_SENSITIVE.matcher(text).find()) return new Eligibility(false, "", "time-sensitive prompt");
        return new Eligibility(true, text, "");
    }

    /** Scope suffix so entries made under one system prompt are never served under another. */
    public static String systemScope(List<Map<String, Object>> messages) {
        StringBuilder sys = new StringBuilder();
        for (Map<String, Object> m : messages) {
            if ("system".equals(m.get("role"))) sys.append(m.getOrDefault("content", "")).append('\n');
        }
        if (sys.isEmpty()) return "";
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(sys.toString().getBytes(StandardCharsets.UTF_8));
            return "|sys:" + HexFormat.of().formatHex(h).substring(0, 12);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
