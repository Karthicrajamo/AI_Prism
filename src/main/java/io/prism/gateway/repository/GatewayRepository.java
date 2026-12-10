package io.prism.gateway.repository;

import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.prism.gateway.config.GatewayConfig.Tenant;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Repository;

/**
 * Persistence for virtual keys, request logs, monthly usage and cache entries (H2 via JdbcTemplate).
 *
 * <p>Budget checks read one row of {@code usage_monthly} (cheap). Usage increments are a single
 * {@code UPDATE ... SET x = x + ?}, serialised by a lock so the insert-if-missing step cannot
 * race; concurrent requests are always both counted.
 */
@Repository
public class GatewayRepository {

    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'")
            .withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("yyyy-MM").withZone(ZoneOffset.UTC);

    public record VirtualKey(String virtualKey, String team, BigDecimal monthlyBudgetUsd, int rpm, Integer tpm,
                             List<String> modelAllowlist, boolean cacheEnabled, Double cacheThreshold,
                             String status) {}

    public record CacheCandidate(long id, float[] embedding, String responseJson) {}

    private final JdbcTemplate jdbc;
    private final ObjectMapper om;
    private final ReentrantLock usageLock = new ReentrantLock();

    public GatewayRepository(JdbcTemplate jdbc, ObjectMapper om) {
        this.jdbc = jdbc;
        this.om = om;
    }

    public static String nowIso() {
        return ISO.format(Instant.now());
    }

    public static String currentMonth() {
        return MONTH.format(Instant.now());
    }

    // ------------------------------------------------------------------ keys
    /**
     * Inserts seed tenants that do not exist yet. Existing keys get their settings refreshed from
     * seed_keys.json (so renaming a model there takes effect), but keep their status and usage history.
     */
    public void seed(List<Tenant> tenants) {
        for (Tenant t : tenants) {
            if (findKey(t.virtualKey()) != null) {
                jdbc.update("""
                        UPDATE virtual_keys SET team = ?, monthly_budget_usd = ?, rpm = ?, tpm = ?, model_allowlist = ?,
                                                cache_enabled = ?, cache_threshold = ?
                        WHERE virtual_key = ?""",
                        t.team(), t.monthlyBudgetUsd(), t.rpm(), t.tpm(), toJson(t.modelAllowlist()),
                        t.cacheEnabled(), t.similarityThreshold(), t.virtualKey());
                continue;
            }
            jdbc.update("""
                    INSERT INTO virtual_keys (virtual_key, team, monthly_budget_usd, rpm, tpm, model_allowlist,
                                              cache_enabled, cache_threshold, status, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'active', ?)""",
                    t.virtualKey(), t.team(), t.monthlyBudgetUsd(), t.rpm(), t.tpm(), toJson(t.modelAllowlist()),
                    t.cacheEnabled(), t.similarityThreshold(), nowIso());
        }
    }

    public VirtualKey findKey(String virtualKey) {
        List<VirtualKey> rows = jdbc.query("SELECT * FROM virtual_keys WHERE virtual_key = ?",
                (rs, i) -> new VirtualKey(rs.getString("virtual_key"), rs.getString("team"),
                        rs.getBigDecimal("monthly_budget_usd"), rs.getInt("rpm"), (Integer) rs.getObject("tpm"),
                        fromJsonList(rs.getString("model_allowlist")), rs.getBoolean("cache_enabled"),
                        (Double) rs.getObject("cache_threshold"), rs.getString("status")),
                virtualKey);
        return rows.isEmpty() ? null : rows.get(0);
    }

    // ------------------------------------------------------------------ usage
    public BigDecimal monthSpend(String virtualKey) {
        List<BigDecimal> rows = jdbc.queryForList(
                "SELECT cost_usd FROM usage_monthly WHERE virtual_key = ? AND billing_month = ?",
                BigDecimal.class, virtualKey, currentMonth());
        return rows.isEmpty() || rows.get(0) == null ? BigDecimal.ZERO : rows.get(0);
    }

    public void addUsage(String virtualKey, long promptTokens, long completionTokens, BigDecimal cost, boolean cacheHit) {
        String month = currentMonth();
        usageLock.lock();
        try {
            int updated = jdbc.update("""
                    UPDATE usage_monthly SET requests = requests + 1, prompt_tokens = prompt_tokens + ?,
                           completion_tokens = completion_tokens + ?, cost_usd = cost_usd + ?, cache_hits = cache_hits + ?
                    WHERE virtual_key = ? AND billing_month = ?""",
                    promptTokens, completionTokens, cost, cacheHit ? 1 : 0, virtualKey, month);
            if (updated == 0) {
                jdbc.update("""
                        INSERT INTO usage_monthly (virtual_key, billing_month, requests, prompt_tokens,
                                                   completion_tokens, cost_usd, cache_hits)
                        VALUES (?, ?, 1, ?, ?, ?, ?)""",
                        virtualKey, month, promptTokens, completionTokens, cost, cacheHit ? 1 : 0);
            }
        } finally {
            usageLock.unlock();
        }
    }

    // ------------------------------------------------------------------ logs
    public void insertLog(Map<String, Object> entry) {
        String cols = String.join(", ", entry.keySet());
        String qs = String.join(", ", entry.keySet().stream().map(k -> "?").toList());
        jdbc.update("INSERT INTO request_logs (" + cols + ") VALUES (" + qs + ")", entry.values().toArray());
    }

    public List<Map<String, Object>> recentLogs(String virtualKey, int limit) {
        String select = """
                SELECT request_id, virtual_key, requested_model, resolved_provider, resolved_model, status, stream,
                       prompt_tokens, completion_tokens, cost_usd, cache_status AS "cache", fallback, route_reason,
                       retries, latency_ms, upstream_ms, error, created_at
                FROM request_logs""";
        if (virtualKey != null && !virtualKey.isBlank()) {
            return jdbc.queryForList(select + " WHERE virtual_key = ? ORDER BY created_at DESC LIMIT ?", virtualKey, limit);
        }
        return jdbc.queryForList(select + " ORDER BY created_at DESC LIMIT ?", limit);
    }

    public Map<String, Object> usageWindow(String virtualKey, String from, String to) {
        Map<String, Object> row = jdbc.queryForMap("""
                SELECT COALESCE(SUM(CASE WHEN status IN ('ok', 'cache_hit') THEN 1 ELSE 0 END), 0) AS requests,
                       COALESCE(SUM(CASE WHEN status = 'cache_hit' THEN 1 ELSE 0 END), 0) AS cache_hits,
                       COALESCE(SUM(CASE WHEN status LIKE 'rejected%' THEN 1 ELSE 0 END), 0) AS rejected,
                       COALESCE(SUM(CASE WHEN status LIKE 'upstream%' THEN 1 ELSE 0 END), 0) AS upstream_errors,
                       COALESCE(SUM(prompt_tokens), 0) AS prompt_tokens,
                       COALESCE(SUM(completion_tokens), 0) AS completion_tokens,
                       COALESCE(SUM(cost_usd), 0) AS cost_usd
                FROM request_logs WHERE virtual_key = ? AND created_at >= ? AND created_at <= ?""",
                virtualKey, from, to);
        Map<String, Object> out = new LinkedHashMap<>(row);
        out.put("cost_usd", new BigDecimal(String.valueOf(row.get("cost_usd"))).stripTrailingZeros());
        return out;
    }

    public List<Map<String, Object>> keysOverview() {
        String month = currentMonth();
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT k.virtual_key, k.team, k.monthly_budget_usd, k.rpm, k.model_allowlist, k.cache_enabled,
                       COALESCE(u.requests, 0) AS requests, COALESCE(u.prompt_tokens, 0) AS prompt_tokens,
                       COALESCE(u.completion_tokens, 0) AS completion_tokens, COALESCE(u.cost_usd, 0) AS cost_usd,
                       COALESCE(u.cache_hits, 0) AS cache_hits,
                       (SELECT COUNT(*) FROM request_logs l WHERE l.virtual_key = k.virtual_key
                          AND l.status LIKE 'rejected%' AND SUBSTRING(l.created_at, 1, 7) = ?) AS rejected
                FROM virtual_keys k
                LEFT JOIN usage_monthly u ON u.virtual_key = k.virtual_key AND u.billing_month = ?
                ORDER BY k.team""", month, month);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>(r);
            m.put("model_allowlist", fromJsonList((String) r.get("model_allowlist")));
            out.add(m);
        }
        return out;
    }

    // ------------------------------------------------------------------ cache
    public List<CacheCandidate> cacheCandidates(String virtualKey, String scope) {
        long now = System.currentTimeMillis();
        jdbc.update("DELETE FROM cache_entries WHERE expires_at < ?", now);
        return jdbc.query("SELECT id, embedding, response_json FROM cache_entries WHERE virtual_key = ? AND scope = ?",
                (rs, i) -> new CacheCandidate(rs.getLong("id"), fromBytes(rs.getBytes("embedding")),
                        rs.getString("response_json")),
                virtualKey, scope);
    }

    public void cachePut(String virtualKey, String scope, String promptText, float[] embedding, String responseJson,
                         long ttlMillis, int maxEntries) {
        long now = System.currentTimeMillis();
        jdbc.update("""
                INSERT INTO cache_entries (virtual_key, scope, prompt_text, embedding, response_json, created_at, expires_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)""",
                virtualKey, scope, promptText, toBytes(embedding), responseJson, now, now + ttlMillis);
        // FIFO eviction beyond the per-key cap
        jdbc.update("""
                DELETE FROM cache_entries WHERE virtual_key = ? AND id NOT IN (
                    SELECT id FROM (SELECT id FROM cache_entries WHERE virtual_key = ? ORDER BY id DESC LIMIT ?) AS newest)""",
                virtualKey, virtualKey, maxEntries);
    }

    public void cacheHit(long id) {
        jdbc.update("UPDATE cache_entries SET hit_count = hit_count + 1 WHERE id = ?", id);
    }

    public List<Map<String, Object>> cacheStats() {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT virtual_key,
                       SUM(CASE WHEN cache_status = 'hit' THEN 1 ELSE 0 END) AS hits,
                       SUM(CASE WHEN cache_status = 'miss' THEN 1 ELSE 0 END) AS misses
                FROM request_logs WHERE cache_status IN ('hit', 'miss') GROUP BY virtual_key""");
        Map<String, Long> entries = new LinkedHashMap<>();
        jdbc.query("SELECT virtual_key, COUNT(*) AS n FROM cache_entries GROUP BY virtual_key",
                (RowCallbackHandler) rs -> entries.put(rs.getString("virtual_key"), rs.getLong("n")));
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            long h = ((Number) r.get("hits")).longValue();
            long m = ((Number) r.get("misses")).longValue();
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("virtual_key", r.get("virtual_key"));
            o.put("hits", h);
            o.put("misses", m);
            o.put("hit_rate", h + m == 0 ? 0.0 : Math.round(10000.0 * h / (h + m)) / 10000.0);
            o.put("entries", entries.getOrDefault((String) r.get("virtual_key"), 0L));
            out.add(o);
        }
        return out;
    }

    // ------------------------------------------------------------------ helpers
    private String toJson(Object o) {
        try {
            return om.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private List<String> fromJsonList(String json) {
        try {
            return om.readValue(json, new TypeReference<List<String>>() {});
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    static byte[] toBytes(float[] v) {
        ByteBuffer b = ByteBuffer.allocate(v.length * 4);
        for (float f : v) b.putFloat(f);
        return b.array();
    }

    static float[] fromBytes(byte[] bytes) {
        ByteBuffer b = ByteBuffer.wrap(bytes);
        float[] v = new float[bytes.length / 4];
        for (int i = 0; i < v.length; i++) v[i] = b.getFloat();
        return v;
    }
}
