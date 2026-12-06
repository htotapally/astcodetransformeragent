package com.aiops.governance.transformer.adapter;

import com.aiops.governance.transformer.model.AgentContracts.VerificationReport;
import com.aiops.governance.transformer.model.AgentContracts.VerificationRequest;
import com.aiops.governance.transformer.port.AgentPorts.BuildVerificationAgent;
import io.micrometer.observation.annotation.Observed;
import io.opentelemetry.context.Context;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

@Component
public class MavenBuildVerificationAgent implements BuildVerificationAgent {
    private static final Logger log = LoggerFactory.getLogger(MavenBuildVerificationAgent.class);
    private static final Executor OTEL_VIRTUAL_EXECUTOR =
            Context.taskWrapping(Executors.newVirtualThreadPerTaskExecutor());

    @Override
    @Observed(name = "agent.verifier", contextualName = "maven-build-verifier")
    public CompletableFuture<VerificationReport> run(VerificationRequest request) {
        return CompletableFuture.supplyAsync(() -> {
            String goal = switch (request.gate().toLowerCase()) {
                case "compile" -> "compile";
                case "test" -> "test";
                default -> "test-compile";
            };

            Path repoDir = Path.of(request.repoDir());
            Path mvnw = repoDir.resolve("mvnw");
            List<String> cmd;
            if (Files.exists(mvnw)) {
                try {
                    String script = Files.readString(mvnw, StandardCharsets.UTF_8).replace("\r\n", "\n");
                    Files.writeString(mvnw, script, StandardCharsets.UTF_8);
                    mvnw.toFile().setExecutable(true);
                } catch (Exception ignored) {
                }
                cmd = List.of("sh", "./mvnw", goal, "-B");
            } else {
                cmd = List.of("mvn", goal, "-B");
            }

            log.info("[VERIFIER] Running '{}' in {}", String.join(" ", cmd), request.repoDir());

            try {
                Process process = new ProcessBuilder(cmd)
                        .directory(new File(request.repoDir()))
                        .redirectErrorStream(true)
                        .start();

                String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                boolean finished = process.waitFor(5, TimeUnit.MINUTES);

                if (!finished) {
                    process.destroyForcibly();
                    return new VerificationReport(false, goal, "Build timed out after 5 minutes.");
                }

                if (process.exitValue() == 0) {
                    return new VerificationReport(true, goal, "");
                }

                String[] lines = output.split("\\R");
                int start = Math.max(0, lines.length - 40);
                String summary = String.join("\n", java.util.Arrays.copyOfRange(lines, start, lines.length));
                return new VerificationReport(false, goal, summary);

            } catch (Exception e) {
                log.error("[VERIFIER] Execution error", e);
                return new VerificationReport(false, goal, "Verifier failed to execute: " + e.getMessage());
            }
        }, OTEL_VIRTUAL_EXECUTOR);
    }
}
