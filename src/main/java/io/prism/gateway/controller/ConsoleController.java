package io.prism.gateway.controller;

import java.util.List;
import java.util.Map;

import io.prism.gateway.config.GatewayConfig;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ResponseBody;

/** Serves the React ops console and a few public conveniences. */
@Controller
public class ConsoleController {

    private final GatewayConfig cfg;

    public ConsoleController(GatewayConfig cfg) {
        this.cfg = cfg;
    }

    /** The React console is built into static/app (npm run build:spring). */
    @GetMapping({"/", "/console", "/app"})
    public String root() {
        return "redirect:/app/";
    }

    @GetMapping("/app/")
    public String app() {
        return "forward:/app/index.html";
    }

    @GetMapping("/health")
    @ResponseBody
    public Map<String, String> health() {
        return Map.of("status", "ok");
    }

    @GetMapping("/v1/models")
    @ResponseBody
    public Map<String, Object> models() {
        var names = new java.util.ArrayList<String>(cfg.aliases().keySet());
        names.add("auto");
        names.addAll(cfg.pricing().keySet());
        List<Map<String, String>> data = names.stream()
                .map(n -> Map.of("id", n, "object", "model", "owned_by", "prism")).toList();
        return Map.of("object", "list", "data", data);
    }
}
