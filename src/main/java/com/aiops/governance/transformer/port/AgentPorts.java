package com.aiops.governance.transformer.port;

import com.aiops.governance.transformer.model.AgentContracts.*;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

public final class AgentPorts {

    public interface TieredLLMRouter {
        CompletableFuture<String> chat(List<Map<String, String>> messages, String tier);
    }

    public interface KnowledgeRetrieverAgent {
        CompletableFuture<KnowledgeResult> retrieve(KnowledgeQuery query);
    }

    public interface BuildVerificationAgent {
        CompletableFuture<VerificationReport> run(VerificationRequest request);
    }
}
