package io.prism.gateway.controller;

import io.prism.gateway.service.GatewayService;
import java.io.IOException;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * OpenAI-compatible data plane. The service writes the response itself (status, x-prism-* headers,
 * JSON body or SSE stream), because a streaming response must commit its headers only after the
 * gateway knows which provider will serve it.
 */
@RestController
public class ChatCompletionsController {

    private final GatewayService gateway;

    public ChatCompletionsController(GatewayService gateway) {
        this.gateway = gateway;
    }

    @PostMapping("/v1/chat/completions")
    public void chat(@RequestHeader(value = "Authorization", required = false) String authorization,
                     @RequestBody(required = false) String body,
                     HttpServletResponse response) throws IOException {
        gateway.handle(authorization, body, response);
    }
}
