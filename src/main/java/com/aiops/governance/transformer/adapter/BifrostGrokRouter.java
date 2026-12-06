package com.aiops.governance.transformer.adapter;

import com.aiops.governance.transformer.port.AgentPorts.TieredLLMRouter;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

@Component
public class BifrostGrokRouter implements TieredLLMRouter {

    private static final Executor OTEL_VIRTUAL_EXECUTOR =
            Context.taskWrapping(Executors.newVirtualThreadPerTaskExecutor());

    @ConfigurationProperties(prefix = "agent.llm")
    public record BifrostProperties(
            String bifrostBaseUrl,
            String bifrostApiKey,
            Map<String, String> tiers
    ) {}

    private final RestClient restClient;
    private final Map<String, String> tierModels;
    private final Tracer tracer = GlobalOpenTelemetry.getTracer("code-transformer-agent");

    public BifrostGrokRouter(BifrostProperties props, RestClient.Builder builder) {
        this.tierModels = (props.tiers() != null && !props.tiers().isEmpty())
                ? props.tiers()
                : Map.of(
                    "edge", "ollama/qwen2.5-coder3b-8k:latest",
                    "heavy", "ollama/qwen2.5-coder:7b",
                    "frontier", "groq/qwen/qwen3.8-27b"
                );

        String baseUrl = (props.bifrostBaseUrl() != null && !props.bifrostBaseUrl().isBlank())
                ? props.bifrostBaseUrl()
                : "http://mcp-bifrost-gateway:8080/v1";

        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(Duration.ofSeconds(300));

        RestClient.Builder configured = builder
                .baseUrl(baseUrl)
                .requestFactory(requestFactory);

        if (props.bifrostApiKey() != null && !props.bifrostApiKey().isBlank()) {
            configured.defaultHeader("Authorization", "Bearer " + props.bifrostApiKey());
        }
        this.restClient = configured.build();
    }

    @Override
    public CompletableFuture<String> chat(List<Map<String, String>> messages, String tier) {
        return CompletableFuture.supplyAsync(() -> {
            String model = tierModels.getOrDefault(tier, tierModels.get("edge"));
            Span span = tracer.spanBuilder("llm.chat." + tier)
                    .setAttribute("gen_ai.request.model", model)
                    .setAttribute("langfuse.observation.type", "generation")
                    .setAttribute("langfuse.observation.input", messages.toString())
                    .startSpan();

            try (Scope ignored = span.makeCurrent()) {
                List<Map<String, String>> effectiveMessages = model.contains("qwen3")
                        ? messages.stream()
                            .map(m -> "user".equals(m.get("role"))
                                    ? Map.of("role", "user", "content", m.get("content") + "\n/no_think")
                                    : m)
                            .toList()
                        : messages;

                Map<String, Object> payload = Map.of(
                        "model", model,
                        "messages", effectiveMessages,
                        "temperature", 0.1,
                        "max_tokens", 8192
                );

                int maxRetries = 4;
                for (int attempt = 1; attempt <= maxRetries; attempt++) {
                    try {
                        BifrostChatResponse response = restClient.post()
                                .uri("/chat/completions")
                                .contentType(MediaType.APPLICATION_JSON)
                                .body(payload)
                                .retrieve()
                                .body(BifrostChatResponse.class);

                        if (response == null || response.choices() == null || response.choices().isEmpty()) {
                            throw new IllegalStateException("Empty response from Bifrost for model: " + model);
                        }
                        Message msg = response.choices().getFirst().message();
                        String content = (msg.content() != null && !msg.content().isBlank())
                                ? msg.content()
                                : (msg.reasoning() != null && !msg.reasoning().isBlank()
                                        ? msg.reasoning()
                                        : msg.reasoning_content());

                        if (content == null || content.isBlank()) {
                            throw new IllegalStateException("Blank content returned by Bifrost for model: " + model);
                        }

                        if (response.usage() != null) {
                            span.setAttribute("gen_ai.usage.input_tokens", response.usage().prompt_tokens());
                            span.setAttribute("gen_ai.usage.output_tokens", response.usage().completion_tokens());
                        }
                        span.setAttribute("langfuse.observation.output", content);
                        return content;
                    } catch (HttpClientErrorException.TooManyRequests e) {
                        if (attempt == maxRetries) throw e;
                        Thread.sleep(45_000L * attempt);
                    } catch (HttpClientErrorException.BadRequest e) {
                        if (attempt == maxRetries || !e.getResponseBodyAsString().contains("tool_use_failed")) {
                            throw e;
                        }
                        Thread.sleep(1_000L * attempt);
                    } catch (IllegalStateException e) {
                        if (attempt == maxRetries) throw e;
                        Thread.sleep(500L * attempt);
                    }
                }
                throw new IllegalStateException("Unreachable");
            } catch (Exception e) {
                span.recordException(e);
                span.setStatus(StatusCode.ERROR, e.getMessage());
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                throw new RuntimeException(e);
            } finally {
                span.end();
            }
        }, OTEL_VIRTUAL_EXECUTOR);
    }

    private long extractRetryAfterMs(String body, long fallbackMs) {
        try {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"retry_after_ms\"\\s*:\\s*(\\d+)").matcher(body);
            if (m.find()) {
                return Long.parseLong(m.group(1));
            }
        } catch (Exception ignored) {
        }
        return fallbackMs;
    }
    
    private record BifrostChatResponse(List<Choice> choices, Usage usage) {}
    private record Choice(Message message) {}
    private record Message(String role, String content, String reasoning, String reasoning_content) {}
    private record Usage(int prompt_tokens, int completion_tokens, int total_tokens) {}
}
