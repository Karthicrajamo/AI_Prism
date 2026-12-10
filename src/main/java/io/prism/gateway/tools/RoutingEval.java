package io.prism.gateway.tools;

import io.prism.gateway.service.DifficultyRouter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * One-command routing eval (classification only, no upstream call):
 * <pre>java -jar target/prism-gateway.jar eval [data/routing_eval.jsonl]</pre>
 * Labels are read here for scoring only; the router never sees them.
 */
public final class RoutingEval {

    private RoutingEval() {}

    public static Map<String, Object> run(Path file, DifficultyRouter router) throws IOException {
        ObjectMapper om = new ObjectMapper();
        List<Map<String, Object>> cases = new ArrayList<>();
        int correct = 0, baseCorrect = 0, total = 0;
        for (String line : Files.readAllLines(file)) {
            if (line.isBlank()) continue;
            JsonNode c = om.readTree(line);
            String prompt = c.get("prompt").asText();
            String expected = c.get("expected_tier").asText();
            DifficultyRouter.RouteDecision d = router.classify(prompt);
            boolean ok = expected.equals(d.tier());
            total++;
            if (ok) correct++;
            if (expected.equals(DifficultyRouter.lengthBaseline(prompt))) baseCorrect++;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", c.get("id").asText());
            row.put("expected", expected);
            row.put("actual", d.tier());
            row.put("correct", ok);
            row.put("score", d.score());
            row.put("reason", d.reason());
            cases.add(row);
        }
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("file", file.toString());
        report.put("total", total);
        report.put("correct", correct);
        report.put("accuracy", total == 0 ? 0.0 : Math.round(10000.0 * correct / total) / 10000.0);
        report.put("length_only_baseline_accuracy", total == 0 ? 0.0 : Math.round(10000.0 * baseCorrect / total) / 10000.0);
        report.put("cases", cases);
        return report;
    }

    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws IOException {
        Path file = Path.of(args.length > 0 ? args[0] : "data/routing_eval.jsonl");
        Map<String, Object> r = run(file, new DifficultyRouter());
        System.out.println("Routing eval: " + file);
        for (Map<String, Object> c : (List<Map<String, Object>>) r.get("cases")) {
            System.out.printf("  %s %-10s expected=%-5s actual=%-5s %s%n",
                    (boolean) c.get("correct") ? "OK  " : "MISS", c.get("id"), c.get("expected"), c.get("actual"),
                    c.get("reason"));
        }
        System.out.printf("%nAccuracy: %d/%d = %.0f%%   (length-only baseline: %.0f%%)%n",
                (int) r.get("correct"), (int) r.get("total"), 100 * (double) r.get("accuracy"),
                100 * (double) r.get("length_only_baseline_accuracy"));
    }
}
