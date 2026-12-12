package com.aiops.governance.transformer.core;

import com.aiops.governance.transformer.model.AgentContracts.KnowledgeQuery;
import com.aiops.governance.transformer.model.AgentContracts.KnowledgeResult;
import com.aiops.governance.transformer.model.AgentContracts.RefactorPolicy;
import com.aiops.governance.transformer.port.AgentPorts.KnowledgeRetrieverAgent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

@Component
public class RepoContextCollector {
    private static final Logger log = LoggerFactory.getLogger(RepoContextCollector.class);
    private static final int MAX_CONTEXT_CHARS = 8000;

    private final RefactorPolicy policy;
    private final KnowledgeRetrieverAgent retriever;

    public RepoContextCollector(RefactorPolicy policy, KnowledgeRetrieverAgent retriever) {
        this.policy = policy;
        this.retriever = retriever;
    }

    public CompletableFuture<List<String>> collectContext(
            Path repoPath, String targetRel, String instructions, String tier, boolean useRag) {

        CompletableFuture<List<String>> baseFuture = useRag
                ? retriever.retrieve(new KnowledgeQuery(
                        policy.language(), repoPath.toString(),
                        targetRel + "\n" + instructions, targetRel,
                        "frontier".equals(tier) ? 6 : 12, false, null))
                    .thenApply(KnowledgeResult::conventionBlocks)
                : CompletableFuture.completedFuture(loadLocalConventions(repoPath));

        return baseFuture.thenApply(ragBlocks -> {
            List<String> blocks = new ArrayList<>();
            appendRelevantMainSources(repoPath, targetRel, instructions, blocks);
            blocks.addAll(ragBlocks);
            return enforceCharBudget(blocks, MAX_CONTEXT_CHARS);
        });
    }

    private List<String> loadLocalConventions(Path repoPath) {
        Path conventions = repoPath.resolve("CONVENTIONS.md");
        return Files.exists(conventions)
                ? List.of("--- CONVENTIONS.md ---\n" + readUtf8Safe(conventions))
                : List.of();
    }

    private void appendRelevantMainSources(
            Path repoPath, String targetRel, String instructions, List<String> blocks) {
        Path targetPath = repoPath.resolve(targetRel);
        String currentTargetCode = Files.exists(targetPath) ? readUtf8Safe(targetPath) : "";
        String searchCorpus = currentTargetCode + "\n" + (instructions != null ? instructions : "");

        for (Path existing : discoverSourceFiles(repoPath)) {
            String relPosix = repoPath.relativize(existing).toString().replace('\\', '/');
            if (relPosix.equals(targetRel) || !relPosix.startsWith("src/main/")) {
                continue;
            }
            String fileName = existing.getFileName().toString();
            String simpleType = fileName.endsWith(".java")
                    ? fileName.substring(0, fileName.length() - 5)
                    : fileName;

            if (searchCorpus.contains(simpleType)) {
                blocks.add("--- " + relPosix + " ---\n" + readUtf8Safe(existing));
            }
        }
    }

    private List<String> enforceCharBudget(List<String> blocks, int maxChars) {
        List<String> bounded = new ArrayList<>();
        int used = 0;
        for (String block : blocks) {
            if (used >= maxChars) break;
            int remaining = maxChars - used;
            if (block.length() <= remaining) {
                bounded.add(block);
                used += block.length();
            } else {
                bounded.add(block.substring(0, remaining) + "\n...[truncated]");
                used = maxChars;
            }
        }
        return bounded;
    }

    public List<Path> discoverSourceFiles(Path repoPath) {
        List<Path> found = new ArrayList<>();
        for (String rootRel : policy.sourceRoots()) {
            Path root = repoPath.resolve(rootRel);
            if (!Files.exists(root)) continue;

            try (Stream<Path> walk = Files.walk(root)) {
                walk.filter(Files::isRegularFile)
                    .filter(p -> !hasIgnoredDir(repoPath.relativize(p)))
                    .filter(p -> !policy.ignoreFiles().contains(p.getFileName().toString()))
                    .sorted()
                    .forEach(found::add);
            } catch (IOException e) {
                log.error("Failed walking source root: {}", root, e);
            }
        }
        return found;
    }

    private boolean hasIgnoredDir(Path relativePath) {
        for (Path part : relativePath) {
            if (policy.ignoreDirs().contains(part.toString())) return true;
        }
        return false;
    }

    public String readUtf8Safe(Path path) {
        try {
            String content = Files.readString(path, StandardCharsets.UTF_8);
            return content.startsWith("\uFEFF") ? content.substring(1) : content;
        } catch (IOException e) {
            return "";
        }
    }
}
