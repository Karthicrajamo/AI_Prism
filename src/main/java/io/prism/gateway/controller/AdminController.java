package io.prism.gateway.controller;

import io.prism.gateway.service.GatewayService;
import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.prism.gateway.service.SemanticCache;
import io.prism.gateway.config.GatewayConfig;
import io.prism.gateway.config.PrismProperties;
import io.prism.gateway.provider.ProviderHealth;
import io.prism.gateway.service.DifficultyRouter;
import io.prism.gateway.tools.RoutingEval;
import io.prism.gateway.repository.GatewayRepository;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Admin plane. Every route needs the admin token in X-Admin-Token (or ?token=). */
@RestController
@RequestMapping("/admin")
public class AdminController {

    static final class Unauthorized extends RuntimeException {}

    private final GatewayRepository store;
    private final SemanticCache cache;
    private final ProviderHealth health;
    private final GatewayConfig cfg;
    private final DifficultyRouter router;
    private final PrismProperties props;

    public AdminController(GatewayRepository store, SemanticCache cache, ProviderHealth health, GatewayConfig cfg,
                           DifficultyRouter router, PrismProperties props) {
        this.store = store;
        this.cache = cache;
        this.health = health;
        this.cfg = cfg;
        this.router = router;
        this.props = props;
    }

    private void auth(String header, String query) {
        String t = header != null ? header : query;
        if (t == null || !t.equals(props.adminToken())) throw new Unauthorized();
    }

    @ExceptionHandler(Unauthorized.class)
    public ResponseEntity<Map<String, Object>> unauthorized() {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .body(GatewayService.errorBody("admin token required (X-Admin-Token header)", "authentication_error"));
    }

    @GetMapping("/usage")
    public Map<String, Object> usage(@RequestHeader(value = "X-Admin-Token", required = false) String token,
                                     @RequestParam(value = "token", required = false) String qToken,
                                     @RequestParam("key") String key,
                                     @RequestParam(value = "from", required = false) String from,
                                     @RequestParam(value = "to", required = false) String to) {
        auth(token, qToken);
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        String start = from != null ? from : today.withDayOfMonth(1).toString();
        String end = to != null ? to : today.toString();
        String endBound = end.length() == 10 ? end + "T23:59:59.999999Z" : end;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("key", key);
        out.put("from", start);
        out.put("to", end);
        out.putAll(store.usageWindow(key, start, endBound));
        return out;
    }

    @GetMapping("/logs")
    public Map<String, Object> logs(@RequestHeader(value = "X-Admin-Token", required = false) String token,
                                    @RequestParam(value = "token", required = false) String qToken,
                                    @RequestParam(value = "key", required = false) String key,
                                    @RequestParam(value = "limit", defaultValue = "50") int limit) {
        auth(token, qToken);
        return Map.of("data", store.recentLogs(key, Math.min(Math.max(limit, 1), 500)));
    }

    @GetMapping("/cache/stats")
    public Map<String, Object> cacheStats(@RequestHeader(value = "X-Admin-Token", required = false) String token,
                                          @RequestParam(value = "token", required = false) String qToken) {
        auth(token, qToken);
        List<Map<String, Object>> perKey = store.cacheStats();
        long h = perKey.stream().mapToLong(r -> ((Number) r.get("hits")).longValue()).sum();
        long m = perKey.stream().mapToLong(r -> ((Number) r.get("misses")).longValue()).sum();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("hits", h);
        out.put("misses", m);
        out.put("hit_rate", h + m == 0 ? 0.0 : Math.round(10000.0 * h / (h + m)) / 10000.0);
        out.put("embedder", cache.embedderName());
        out.put("per_key", perKey);
        return out;
    }

    @GetMapping("/keys")
    public Map<String, Object> keys(@RequestHeader(value = "X-Admin-Token", required = false) String token,
                                    @RequestParam(value = "token", required = false) String qToken) {
        auth(token, qToken);
        return Map.of("data", store.keysOverview());
    }

    @GetMapping("/providers/health")
    public Map<String, Object> providerHealth(@RequestHeader(value = "X-Admin-Token", required = false) String token,
                                              @RequestParam(value = "token", required = false) String qToken) {
        auth(token, qToken);
        return Map.of("data", health.snapshot(new ArrayList<>(cfg.providers().keySet()),
                cfg.degradedErrorRate(), cfg.degradedP95Ms()));
    }

    @GetMapping("/route")
    public Map<String, Object> route(@RequestHeader(value = "X-Admin-Token", required = false) String token,
                                     @RequestParam(value = "token", required = false) String qToken,
                                     @RequestParam("prompt") String prompt) {
        auth(token, qToken);
        DifficultyRouter.RouteDecision d = router.classify(prompt);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tier", d.tier());
        out.put("difficulty", d.difficulty());
        out.put("score", d.score());
        out.put("reason", d.reason());
        return out;
    }

    @GetMapping("/routing-eval")
    public Map<String, Object> routingEval(@RequestHeader(value = "X-Admin-Token", required = false) String token,
                                           @RequestParam(value = "token", required = false) String qToken)
            throws IOException {
        auth(token, qToken);
        return RoutingEval.run(Path.of(props.dataDir(), "routing_eval.jsonl"), router);
    }
}
