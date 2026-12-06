package com.aiops.governance.transformer.api;

import com.aiops.governance.transformer.core.CodeTransformerAgent;
import com.aiops.governance.transformer.model.AgentContracts.ArchitecturePlan;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.api.trace.Span;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

@RestController
public class A2aAgentController {
    private static final Logger log = LoggerFactory.getLogger(A2aAgentController.class);

    private final CodeTransformerAgent transformerAgent;
    private final ObjectMapper objectMapper;

    public A2aAgentController(CodeTransformerAgent transformerAgent, ObjectMapper objectMapper) {
        this.transformerAgent = transformerAgent;
        this.objectMapper = objectMapper;
    }

    @GetMapping({ "/.well-known/agent.json", "/.well-known/agent-card.json" })
    public Map<String, Object> agentCard() {
        return Map.of(
                "name", "ast-code-transformer-agent",
                "description", "AST-validated Java refactoring & code transformation agent with Maven build verification",
                "version", "0.1.0",
                "supportedInterfaces", List.of(Map.of(
                        "url", "http://ast-code-transformer-agent:8080/a2a",
                        "protocolBinding", "JSONRPC",
                        "protocolVersion", "1.0"
                )),
                "capabilities", Map.of(
                        "streaming", false,
                        "pushNotifications", false
                ),
                "defaultInputModes", List.of("application/json", "text/plain"),
                "defaultOutputModes", List.of("application/json"),
                "skills", List.of(Map.of(
                        "id", "java-ast-refactor",
                        "name", "Java AST Refactoring & Build Verification",
                        "description", "Executes multi-step Java code transformations verified via JavaParser AST and Maven",
                        "tags", List.of("java", "refactoring", "ast", "maven")
                ))
        );
    }

    @PostMapping("/a2a")
    public CompletableFuture<Map<String, Object>> handleA2aRpc(@RequestBody Map<String, Object> rpcRequest) {
        Object id = rpcRequest.getOrDefault("id", 1);
        @SuppressWarnings("unchecked")
        Map<String, Object> params = (Map<String, Object>) rpcRequest.getOrDefault("params", Map.of());

        ArchitecturePlan plan = extractPlan(params);
        Span rootSpan = Span.current();
        if (rootSpan.getSpanContext().isValid()) {
            rootSpan.setAttribute("langfuse.trace.input", "Goal: " + plan.goal() + " | Repo: " + plan.repoDir());
        }

        String taskId = "task-" + UUID.randomUUID();
        String contextId = "ctx-" + UUID.randomUUID();

        return transformerAgent.run(plan, 3, 1, true)
                .thenApply(report -> {
                    if (rootSpan.getSpanContext().isValid()) {
                        rootSpan.setAttribute("langfuse.trace.output",
                                "success=" + report.success() + ", steps=" + report.stepsCompleted() + "/" + report.totalSteps());
                    }
                    return Map.of(
                            "jsonrpc", "2.0",
                            "id", id,
                            "result", Map.of(
                                    "task", Map.of(
                                            "id", taskId,
                                            "contextId", contextId,
                                            "status", Map.of("state", report.success() ? "TASK_STATE_COMPLETED" : "TASK_STATE_FAILED"),
                                            "artifacts", List.of(Map.of(
                                                    "artifactId", "art-" + UUID.randomUUID(),
                                                    "name", "execution-report",
                                                    "parts", List.of(Map.of("data", report))
                                            ))
                                    )
                            )
                    );
                });
    }

    @SuppressWarnings("unchecked")
    private ArchitecturePlan extractPlan(Map<String, Object> params) {
        if (params.containsKey("plan")) {
            return objectMapper.convertValue(params.get("plan"), ArchitecturePlan.class);
        }
        Map<String, Object> message = (Map<String, Object>) params.getOrDefault("message", Map.of());
        List<Map<String, Object>> parts = (List<Map<String, Object>>) message.getOrDefault("parts", List.of());
        for (Map<String, Object> part : parts) {
            if (part.containsKey("data")) {
                return objectMapper.convertValue(part.get("data"), ArchitecturePlan.class);
            }
            if (part.containsKey("text")) {
                try {
                    return objectMapper.readValue(part.get("text").toString(), ArchitecturePlan.class);
                } catch (Exception ignored) {
                }
            }
        }
        log.error("Unrecognized A2A params payload: {}", params);
        throw new IllegalArgumentException("Expected ArchitecturePlan in params.plan or message.parts[].data");
    }
}
