package com.aiops.governance.transformer.adapter;

import com.aiops.governance.transformer.model.AgentContracts.KnowledgeQuery;
import com.aiops.governance.transformer.model.AgentContracts.KnowledgeResult;
import com.aiops.governance.transformer.port.AgentPorts.KnowledgeRetrieverAgent;
import io.micrometer.observation.annotation.Observed;
import io.opentelemetry.context.Context;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

@Component
public class LocalKnowledgeRetrieverAgent implements KnowledgeRetrieverAgent {
    private static final Executor OTEL_VIRTUAL_EXECUTOR =
            Context.taskWrapping(Executors.newVirtualThreadPerTaskExecutor());

    @Override
    @Observed(name = "agent.knowledge.retriever", contextualName = "local-knowledge-retriever")
    public CompletableFuture<KnowledgeResult> retrieve(KnowledgeQuery query) {
        return CompletableFuture.supplyAsync(() -> {
            List<String> blocks = new ArrayList<>();
            Path conventions = Path.of(query.repoDir(), "CONVENTIONS.md");
            if (Files.exists(conventions)) {
                try {
                    blocks.add("--- CONVENTIONS.md ---\n" + Files.readString(conventions, StandardCharsets.UTF_8));
                } catch (Exception ignored) {
                }
            }
            return new KnowledgeResult(blocks, null);
        }, OTEL_VIRTUAL_EXECUTOR);
    }
}
