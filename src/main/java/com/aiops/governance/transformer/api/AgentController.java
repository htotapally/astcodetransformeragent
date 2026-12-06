package com.aiops.governance.transformer.api;

import com.aiops.governance.transformer.core.CodeTransformerAgent;
import com.aiops.governance.transformer.model.AgentContracts.ArchitecturePlan;
import com.aiops.governance.transformer.model.AgentContracts.ExecutionReport;
import io.opentelemetry.api.trace.Span;
import org.springframework.web.bind.annotation.*;

import java.util.concurrent.CompletableFuture;

@RestController
@RequestMapping("/api/agent")
public class AgentController {

    private final CodeTransformerAgent transformerAgent;

    public AgentController(CodeTransformerAgent transformerAgent) {
        this.transformerAgent = transformerAgent;
    }

    @PostMapping("/execute")
    public CompletableFuture<ExecutionReport> executePlan(
            @RequestBody ArchitecturePlan plan,
            @RequestParam(defaultValue = "3") int maxAttempts,
            @RequestParam(defaultValue = "1") int startStep,
            @RequestParam(defaultValue = "true") boolean useRag) {
        Span rootSpan = Span.current();
        if (rootSpan.getSpanContext().isValid()) {
            rootSpan.setAttribute("langfuse.trace.input", "Goal: " + plan.goal() + " | Repo: " + plan.repoDir());
        }
        return transformerAgent.run(plan, maxAttempts, startStep, useRag)
                .thenApply(report -> {
                    if (rootSpan.getSpanContext().isValid()) {
                        rootSpan.setAttribute("langfuse.trace.output",
                                "success=" + report.success() + ", steps=" + report.stepsCompleted() + "/" + report.totalSteps());
                    }
                    return report;
                });
    }
}
