package com.aiops.governance.transformer.core;

import com.aiops.governance.transformer.model.AgentContracts.*;
import com.aiops.governance.transformer.port.AgentPorts.KnowledgeRetrieverAgent;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.observation.annotation.Observed;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.context.Context;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.nio.file.Files;

@Service
public class CodeTransformerAgent {
    private static final Logger log = LoggerFactory.getLogger(CodeTransformerAgent.class);
    private static final Executor OTEL_VIRTUAL_EXECUTOR =
            Context.taskWrapping(Executors.newVirtualThreadPerTaskExecutor());

    private final RefactorPolicy policy;
    private final TargetFileGenerator fileGenerator;
    private final KnowledgeRetrieverAgent retriever;
    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final String buildVerifierUrl;

    public CodeTransformerAgent(
            RefactorPolicy policy,
            TargetFileGenerator fileGenerator,
            KnowledgeRetrieverAgent retriever,
            RestClient.Builder restClientBuilder,
            ObjectMapper objectMapper,
            @Value("${aiops.build-verifier.url:http://mcp-bifrost-gateway:8080/mcp/buildverifier}") String buildVerifierUrl) {
        this.policy = policy;
        this.fileGenerator = fileGenerator;
        this.retriever = retriever;
        this.restClient = restClientBuilder.build();
        this.objectMapper = objectMapper;
        this.buildVerifierUrl = buildVerifierUrl;
    }


    @Observed(name = "agent.code.transformer", contextualName = "code-transformer-agent")
    public CompletableFuture<ExecutionReport> run(
            ArchitecturePlan plan, int maxAttempts, int startStep, boolean useRag) {

        return CompletableFuture.supplyAsync(() -> {
            Path repoPath = Path.of(plan.repoDir());
            Set<String> allModified = new TreeSet<>();
            List<RescueEpisode> rescueEpisodes = new ArrayList<>();
            int stepsCompleted = 0;
            String lastErrs = "";

            for (PlanStep step : plan.steps()) {
                if (step.step() < startStep) {
                    stepsCompleted++;
                    continue;
                }

                log.info("=== STEP {}/{}: {} (gate: {}) ===", step.step(), plan.steps().size(), step.name(), step.gate());
                lastErrs = "";
                String firstErr = "";
                String firstFailedTier = "";
                boolean passed = false;

                for (int attempt = 1; attempt <= maxAttempts; attempt++) {
                    String tier = (attempt == 1) ? "edge" : (attempt == 2 ? "heavy" : "frontier");
                    log.info("[ATTEMPT {}/{}] Tier={} | Targets={}", attempt, maxAttempts, tier, step.targets());

                    try {
                        generateStepTargets(repoPath, step, tier, lastErrs, useRag);
                    } catch (Exception genEx) {
                        Throwable cause = (genEx instanceof CompletionException && genEx.getCause() != null)
                                ? genEx.getCause()
                                : genEx;
                        String genErr = "Code generation / AST validation failed: " + cause.getMessage();
                        if (attempt == 1) {
                            firstErr = genErr;
                            firstFailedTier = tier;
                        }
                        lastErrs = genErr;
                        log.warn("[RETRY] Step {} attempt {} failed AST/generation:\n{}", step.step(), attempt, lastErrs);
                        continue;
                    }

                    VerificationReport ver = verifyViaBifrost(repoPath, step.gate());

                    if (ver.passed()) {
                        log.info("[PASS] Step {} passed '{}' on attempt {}!", step.step(), step.gate(), attempt);
                        if (attempt > 1 && !firstErr.isEmpty()) {
                            rescueEpisodes.add(new RescueEpisode(
                                    step.step(), step.name(), step.gate(), List.copyOf(step.targets()),
                                    firstFailedTier.isEmpty() ? "edge" : firstFailedTier, tier,
                                    firstErr, String.join(" ", step.instructions().values())
                            ));
                        }
                        allModified.addAll(step.targets());
                        stepsCompleted++;
                        passed = true;
                        break;
                    }

                    if (attempt == 1) {
                        firstErr = ver.errorSummary();
                        firstFailedTier = tier;
                    }
                    lastErrs = ver.errorSummary();
                    log.warn("[RETRY] Step {} attempt {} failed {}:\n{}", step.step(), attempt, ver.stage(), lastErrs);
                }

                if (!passed) {
                    return new ExecutionReport(plan.repoDir(), plan.goal(), false, stepsCompleted,
                            plan.steps().size(), new ArrayList<>(allModified), rescueEpisodes, lastErrs);
                }
            }

            return new ExecutionReport(plan.repoDir(), plan.goal(), true, stepsCompleted,
                    plan.steps().size(), new ArrayList<>(allModified), rescueEpisodes, null);
        }, OTEL_VIRTUAL_EXECUTOR);
    }
    
    private CompletableFuture<String> enrichWithErrorHints(
            Path repoPath, String targetFile, String baseInstr, String lastErrs, boolean useRag) {
        if (lastErrs.isEmpty()) return CompletableFuture.completedFuture(baseInstr);

        String failureBlock = "\n\nPrevious attempt failed verification with:\n" + lastErrs;
        if (!useRag) return CompletableFuture.completedFuture(baseInstr + failureBlock + "\nFix every issue above cleanly.");

        KnowledgeQuery hintQuery = new KnowledgeQuery(
                policy.language(), repoPath.toString(), targetFile, null, 4, true, lastErrs
        );
        return retriever.retrieve(hintQuery).thenApply(k -> {
            String hint = (k.episodicHint() != null && !k.episodicHint().isBlank())
                    ? "\nHistorical fix hint:\n" + k.episodicHint()
                    : "";
            return baseInstr + failureBlock + hint + "\nFix every issue above cleanly.";
        });
    }

    private void sleepQuietly(long millis) {
        try {
            TimeUnit.MILLISECONDS.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
    
    @Observed(name = "agent.verifier", contextualName = "maven-build-verifier")
    private VerificationReport verifyViaBifrost(Path repoPath, String gate) {
        String gateLower = gate.toLowerCase();
        String remoteGoal = switch (gateLower) {
            case "compile", "test-compile" -> "COMPILE";
            case "test" -> "TEST";
            case "archunit" -> "ARCHUNIT_ONLY";
            default -> "COMPILE";
        };

        String targetWorkspace = repoPath.toString().startsWith("/workspaces")
                ? repoPath.toString()
                : "/workspaces/" + repoPath.toAbsolutePath().normalize().getFileName();

        log.info("[VERIFIER] Delegating '{}' for {} to {}", remoteGoal, targetWorkspace, buildVerifierUrl);

        try {
            Map<String, Object> mcpPayload = Map.of(
                    "jsonrpc", "2.0",
                    "id", UUID.randomUUID().toString(),
                    "method", "tools/call",
                    "params", Map.of(
                            "name", "verify_maven_build",
                            "arguments", Map.of(
                                    "workspacePath", targetWorkspace,
                                    "goal", remoteGoal,
                                    "timeoutSeconds", 300
                            )
                    )
            );

            JsonNode rpcResponse = restClient.post()
                    .uri(buildVerifierUrl)
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("Accept", "application/json, text/event-stream")
                    .headers(headers -> GlobalOpenTelemetry.getPropagators()
                            .getTextMapPropagator()
                            .inject(Context.current(), headers, (h, k, v) -> {
                                if (h != null) h.set(k, v);
                            }))
                    .body(mcpPayload)
                    .retrieve()
                    .body(JsonNode.class);

            if (rpcResponse == null || rpcResponse.has("error")) {
                String err = rpcResponse == null ? "Empty response" : rpcResponse.get("error").toString();
                return new VerificationReport(false, gateLower, "Bifrost buildverifier error: " + err);
            }

            String resultJsonText = rpcResponse.path("result").path("content").get(0).path("text").asText();
            JsonNode result = objectMapper.readTree(resultJsonText);

            if (result.path("success").asBoolean(false)) {
                return new VerificationReport(true, gateLower, "");
            }

            StringBuilder summary = new StringBuilder();
            for (JsonNode err : result.path("compilerErrors")) {
                summary.append(String.format("[ERROR] %s:[%d,%d] %s%n",
                        err.path("filePath").asText(),
                        err.path("line").asInt(),
                        err.path("column").asInt(),
                        err.path("message").asText()));
            }
            for (JsonNode fail : result.path("testFailures")) {
                summary.append(String.format("[%s] %s#%s: %s%n%s%n",
                        fail.path("failureType").asText(),
                        fail.path("testClass").asText(),
                        fail.path("testMethod").asText(),
                        fail.path("message").asText(),
                        fail.path("stackTraceSnippet").asText()));
            }
            if (summary.isEmpty()) {
                summary.append(result.path("rawTailOutput").asText());
            }

            return new VerificationReport(false, gateLower, summary.toString().trim());
        } catch (Exception e) {
            log.error("[VERIFIER] Bifrost buildverifier call failed", e);
            return new VerificationReport(false, gateLower, "Verifier failed: " + e.getMessage());
        }
    }
    
    private void generateStepTargets(Path repoPath, PlanStep step, String tier, String lastErrs, boolean useRag) {
        List<String> targetsToRun = filterFailingTargets(repoPath, step.targets(), lastErrs);
        int maxConcurrency = "frontier".equals(tier) ? 1 : 2;
        Semaphore gate = new Semaphore(maxConcurrency);

        List<CompletableFuture<Void>> futures = new ArrayList<>();
        for (int idx = 0; idx < targetsToRun.size(); idx++) {
            final int index = idx;
            final String tf = targetsToRun.get(idx);

            CompletableFuture<Void> task = CompletableFuture.runAsync(() -> {
                boolean acquired = false;
                try {
                    gate.acquire();
                    acquired = true;
                    if (index > 0 && "frontier".equals(tier)) {
                        sleepQuietly(45000);
                    }
                    String baseInstr = step.instructions().getOrDefault(tf, "");
                    String finalInstr = enrichWithErrorHints(repoPath, tf, baseInstr, lastErrs, useRag).join();
                    fileGenerator.generate(repoPath, tf, finalInstr, tier, useRag).join();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                } finally {
                    if (acquired) {
                        gate.release();
                    }
                }
            }, OTEL_VIRTUAL_EXECUTOR);

            futures.add(task);
        }

        CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
    }
    
    private List<String> filterFailingTargets(Path repoPath, List<String> stepTargets, String errorOutput) {
        if (errorOutput == null || errorOutput.isBlank()) {
            return stepTargets;
        }
        List<String> failing = stepTargets.stream()
                .filter(target -> {
                    Path p = repoPath.resolve(target);
                    if (!Files.exists(p)) {
                        return true; // Blocked pre-disk write or not yet created -> must generate
                    }
                    String fileName = p.getFileName().toString();
                    return errorOutput.contains(target) || errorOutput.contains(fileName);
                })
                .toList();

        if (!failing.isEmpty() && failing.size() < stepTargets.size()) {
            List<String> frozen = stepTargets.stream().filter(t -> !failing.contains(t)).toList();
            log.info("[CHECKPOINT] Freezing passing targets={} | Regenerating ONLY failing={}", frozen, failing);
            return failing;
        }
        return stepTargets;
    }
    
}


/*
private void generateStepTargets(Path repoPath, PlanStep step, String tier, String lastErrs, boolean useRag) {
    List<String> targetsToRun = step.targets();
    int maxConcurrency = "frontier".equals(tier) ? 1 : 2;
    Semaphore gate = new Semaphore(maxConcurrency);

    List<CompletableFuture<Void>> futures = new ArrayList<>();
    for (int idx = 0; idx < targetsToRun.size(); idx++) {
        final int index = idx;
        final String tf = targetsToRun.get(idx);

        CompletableFuture<Void> task = CompletableFuture.runAsync(() -> {
            boolean acquired = false;
            try {
                gate.acquire();
                acquired = true;
                if (index > 0 && "frontier".equals(tier)) {
                    sleepQuietly(45000);
                }
                String baseInstr = step.instructions().getOrDefault(tf, "");
                String finalInstr = enrichWithErrorHints(repoPath, tf, baseInstr, lastErrs, useRag).join();
                fileGenerator.generate(repoPath, tf, finalInstr, tier, useRag).join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException(e);
            } finally {
                if (acquired) {
                    gate.release();
                }
            }
        }, OTEL_VIRTUAL_EXECUTOR);

        futures.add(task);
    }

    CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
}
*/

