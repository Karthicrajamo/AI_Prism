package io.prism.gateway.config;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import com.sun.net.httpserver.HttpServer;
import io.prism.gateway.tools.MockProvider;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Starts the mock AI providers alpha (:9001) and beta (:9002) inside the gateway when
 * {@code prism.start-mocks=true}, so {@code mvnw spring-boot:run} is the only command needed.
 * If a port is already taken (mocks started by hand), that mock is skipped.
 */
@Component
public class MockProvidersStarter {

    private static final Logger log = LoggerFactory.getLogger(MockProvidersStarter.class);

    private final PrismProperties props;
    private final List<HttpServer> servers = new ArrayList<>();

    public MockProvidersStarter(PrismProperties props) {
        this.props = props;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (!props.startMocks()) return;
        startMock("alpha", 9001);
        startMock("beta", 9002);
    }

    private void startMock(String name, int port) {
        try {
            servers.add(new MockProvider(name, null).start(port));
            log.info("Mock provider '{}' running on http://localhost:{}", name, port);
        } catch (IOException e) {
            log.warn("Mock provider '{}' not started: port {} is in use ({})", name, port, e.getMessage());
        }
    }

    @PreDestroy
    public void stop() {
        servers.forEach(s -> s.stop(0));
    }
}
