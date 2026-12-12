package com.aiops.governance.transformer.core;

import com.aiops.governance.transformer.guardrail.PreCompileArchAstGuardrail;
import com.aiops.governance.transformer.model.AgentContracts.RefactorPolicy;
import com.aiops.governance.transformer.port.AgentPorts.TieredLLMRouter;
import io.micrometer.observation.annotation.Observed;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

@Component
public class TargetFileGenerator {
    private static final Logger log = LoggerFactory.getLogger(TargetFileGenerator.class);

    private final RefactorPolicy policy;
    private final RepoContextCollector contextCollector;
    private final AstCodeSanitizer astSanitizer;
    private final TieredLLMRouter router;

    public TargetFileGenerator(
            RefactorPolicy policy,
            RepoContextCollector contextCollector,
            AstCodeSanitizer astSanitizer,
            TieredLLMRouter router) {
        this.policy = policy;
        this.contextCollector = contextCollector;
        this.astSanitizer = astSanitizer;
        this.router = router;
    }

    @Observed(name = "agent.target.generator", contextualName = "target-file-generator")
    public CompletableFuture<Void> generate(
            Path repoPath, String targetRel, String instructions, String tier, boolean useRag) {

        Path targetPath = repoPath.resolve(targetRel);
        String fileName = targetPath.getFileName().toString();
        String expectedType = fileName.contains(".") ? fileName.substring(0, fileName.lastIndexOf('.')) : fileName;

        try {
            Files.createDirectories(targetPath.getParent());
        } catch (IOException e) {
            return CompletableFuture.failedFuture(e);
        }

        return contextCollector.collectContext(repoPath, targetRel, instructions, tier, useRag)
                .thenCompose(ctxBlocks -> {
                    String prompt = buildPrompt(targetPath, targetRel, expectedType, ctxBlocks, instructions);
                    return router.chat(List.of(Map.of("role", "user", "content", prompt)), tier);
                })
                .thenAccept(raw -> writeIfValid(repoPath, targetPath, targetRel, raw, tier));
    }

    private String buildPrompt(
            Path targetPath, String targetRel, String expectedType, List<String> ctxBlocks, String instructions) {

        String currentCode = Files.exists(targetPath) ? contextCollector.readUtf8Safe(targetPath) : "";
        String currentSection = currentCode.isEmpty() ? "" : "Current content of " + targetRel + ":\n" + currentCode + "\n\n";

        boolean isCSharp = targetRel != null && targetRel.toLowerCase().endsWith(".cs");
        String langLabel = isCSharp ? "C# / .NET 10" : policy.language();
        String fenceLang = isCSharp ? "csharp" : policy.language();
        String fence = "`".repeat(3);
        String typeRule = (isCSharp && "Program".equalsIgnoreCase(expectedType))
                ? "top-level statements Program.cs"
                : "top-level public type MUST match filename '" + expectedType + "'";

        return String.format(
                "You are a principal %s software architect.\n" +
                "Target file: %s (%s)\n\n" +
                "Context files:\n%s\n\n%sTask:\n%s\n\n" +
                "CRITICAL: Output ONLY a single fenced %s%s code block containing the complete, compilable file for %s " +
                "(replacing its previous contents entirely—never duplicate declarations or omit existing code). No explanations.",
                langLabel, targetRel, typeRule,
                String.join("\n\n", ctxBlocks), currentSection, instructions,
                fence, fenceLang, targetRel
        );
    }

    private void writeIfValid(Path repoPath, Path targetPath, String targetRel, String raw, String tier) {
        AstCodeSanitizer.SanitizeResult result = astSanitizer.validateAndSanitize(raw, targetRel, repoPath);

        if (!result.valid()) {
            log.warn("[WARN] Invalid AST or missing block for {} via {}: {}", targetRel, tier, result.error());
            throw new IllegalStateException("AST validation failed for " + targetRel + ": " + result.error());
        }

        PreCompileArchAstGuardrail.GuardrailOutcome outcome =
                PreCompileArchAstGuardrail.sanitizeAndValidate(repoPath, targetRel, result.code());

        if (!outcome.violations().isEmpty()) {
            String violationReport = String.join("\n", outcome.violations());
            log.warn("[PRE-ARCH-BLOCK] {} blocked before disk write via {} ({} violations):\n{}",
                    targetRel, tier, outcome.violations().size(), violationReport);
            throw new IllegalStateException("Pre-compile ArchUnit AST violations in " + targetRel + ":\n" + violationReport);
        }

        try {
            Files.writeString(targetPath, outcome.repairedCode(), StandardCharsets.UTF_8);
            log.info("[WROTE-AST] {} ({} lines) via {}", targetRel, outcome.repairedCode().lines().count(), tier);
        } catch (IOException e) {
            throw new RuntimeException("Failed writing " + targetRel, e);
        }
    }
}