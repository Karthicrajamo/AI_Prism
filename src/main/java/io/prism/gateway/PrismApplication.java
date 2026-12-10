package io.prism.gateway;

import java.util.Arrays;

import io.prism.gateway.tools.RoutingEval;
import io.prism.gateway.tools.LoadTest;
import io.prism.gateway.tools.MockProvider;
import io.prism.gateway.tools.SmokeTest;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * Prism LLM gateway. One jar, several commands:
 * <pre>
 *   java -jar target/prism-gateway.jar                                   run the gateway on :8080
 *   java -jar target/prism-gateway.jar mock  --port 9001 --name alpha    mock OpenAI-compatible provider
 *   java -jar target/prism-gateway.jar smoke --url http://localhost:8080 --key KEY [--model fast]
 *   java -jar target/prism-gateway.jar load  --url http://localhost:8080 --key KEY --requests 30 --concurrency 10 --rpm-limit 10
 *   java -jar target/prism-gateway.jar eval  [data/routing_eval.jsonl]   routing eval, no server
 * </pre>
 * The tool commands run without starting Spring.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class PrismApplication {

    public static void main(String[] args) throws Exception {
        String command = args.length > 0 ? args[0] : "";
        String[] rest = args.length > 0 ? Arrays.copyOfRange(args, 1, args.length) : args;
        switch (command) {
            case "mock" -> MockProvider.main(rest);
            case "smoke" -> SmokeTest.main(rest);
            case "load" -> LoadTest.main(rest);
            case "eval" -> RoutingEval.main(rest);
            default -> SpringApplication.run(PrismApplication.class, args);
        }
    }
}
