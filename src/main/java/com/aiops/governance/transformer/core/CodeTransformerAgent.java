package com.aiops.governance.transformer.core;

import com.aiops.governance.transformer.model.AgentContracts.*;
import com.aiops.governance.transformer.port.AgentPorts.BuildVerificationAgent;
import com.aiops.governance.transformer.port.AgentPorts.KnowledgeRetrieverAgent;
import io.micrometer.observation.annotation.Observed;
import io.opentelemetry.context.Context;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

@Service
public class CodeTransformerAgent {
    private static final Logger log = LoggerFactory.getLogger(CodeTransformerAgent.class);
    private static final Executor OTEL_VIRTUAL_EXECUTOR =
            Context.taskWrapping(Executors.newVirtualThreadPerTaskExecutor());

    private final RefactorPolicy policy;
    private final TargetFileGenerator fileGenerator;
    private final BuildVerificationAgent verifierAgent;
    private final KnowledgeRetrieverAgent retriever;

    public CodeTransformerAgent(
            RefactorPolicy policy,
            TargetFileGenerator fileGenerator,
            BuildVerificationAgent verifierAgent,
            KnowledgeRetrieverAgent retriever) {
        this.policy = policy;
        this.fileGenerator = fileGenerator;
        this.verifierAgent = verifierAgent;
        this.retriever = retriever;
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

                    VerificationReport ver = verifierAgent.run(
                            new VerificationRequest(policy.language(), repoPath.toString(), step.targets(), step.gate(), useRag)
                    ).join();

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
}
