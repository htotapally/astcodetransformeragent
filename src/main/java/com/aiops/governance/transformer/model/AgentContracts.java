package com.aiops.governance.transformer.model;

import org.springframework.boot.context.properties.ConfigurationProperties;
import java.util.List;
import java.util.Map;

public final class AgentContracts {

    @ConfigurationProperties(prefix = "agent.policy")
    public record RefactorPolicy(
            String language,
            List<String> sourceRoots,
            List<String> ignoreDirs,
            List<String> ignoreFiles,
            List<String> contextManifests
    ) {}

    public record PlanStep(
            int step,
            String name,
            String gate,
            List<String> targets,
            Map<String, String> instructions
    ) {}

    public record ArchitecturePlan(
            String repoDir,
            String goal,
            List<PlanStep> steps
    ) {}

    public record KnowledgeQuery(
            String domainPack,
            String repoDir,
            String query,
            String excludeFile,
            int topK,
            boolean includeEpisodicHints,
            String errorContext
    ) {}

    public record KnowledgeResult(
            List<String> conventionBlocks,
            String episodicHint
    ) {}

    public record VerificationRequest(
            String domainPack,
            String repoDir,
            List<String> targets,
            String gate,
            boolean useRag
    ) {}

    public record VerificationReport(
            boolean passed,
            String stage,
            String errorSummary
    ) {}

    public record RescueEpisode(
            int stepNum,
            String stepName,
            String gate,
            List<String> targets,
            String failedTier,
            String rescuedByTier,
            String firstError,
            String finalInstructions
    ) {}

    public record ExecutionReport(
            String repoDir,
            String goal,
            boolean success,
            int stepsCompleted,
            int totalSteps,
            List<String> modifiedFiles,
            List<RescueEpisode> rescueEpisodes,
            String lastError
    ) {}
}
