package com.aiops.governance.transformer.core;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.TypeDeclaration;
import io.micrometer.observation.annotation.Observed;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Component
public class AstCodeSanitizer {

    private final JavaParser javaParser = new JavaParser(
            new ParserConfiguration().setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21)
    );

    public record SanitizeResult(boolean valid, String code, String error) {}

    @Observed(name = "ast.sanitizer", contextualName = "ast-code-sanitizer")
    public SanitizeResult validateAndSanitize(String rawResponse, String relativeFilePath, Path repoPath) {
        String extracted = extractCodeBlock(rawResponse);
        if (extracted.isBlank()) {
            return new SanitizeResult(false, null, "LLM response contained no code block or empty output.");
        }
        try {
            ParseResult<CompilationUnit> parseResult = javaParser.parse(extracted);
            if (!parseResult.isSuccessful() || parseResult.getResult().isEmpty()) {
                String problems = parseResult.getProblems().stream()
                        .map(Object::toString)
                        .collect(Collectors.joining("; "));
                return new SanitizeResult(false, null, "JavaParser AST syntax error: " + problems);
            }
            CompilationUnit cu = parseResult.getResult().get();
            String expectedTypeName = stripJavaExtension(Path.of(relativeFilePath).getFileName().toString());
            alignPackageDeclaration(cu, relativeFilePath);
            alignTopLevelPublicType(cu, expectedTypeName);
            healCommonImports(cu);
            if (repoPath != null) {
            	promoteAndDeduplicateNestedTypes(cu, repoPath);
                healProjectImports(cu, repoPath);
            }
            return new SanitizeResult(true, cu.toString(), null);
        } catch (Exception e) {
            return new SanitizeResult(false, null, "JavaParser AST syntax error: " + e.getMessage());
        }
    }

    public SanitizeResult validateAndSanitize(String rawResponse, String relativeFilePath) {
        return validateAndSanitize(rawResponse, relativeFilePath, null);
    }

    public Optional<String> sanitizeAndValidate(String rawResponse, String relativeFilePath) {
        SanitizeResult res = validateAndSanitize(rawResponse, relativeFilePath, null);
        return res.valid() ? Optional.of(res.code()) : Optional.empty();
    }

    public Optional<String> extractAndValidate(String rawResponse, String expectedTypeName) {
        return sanitizeAndValidate(rawResponse, expectedTypeName);
    }

    private void alignPackageDeclaration(CompilationUnit cu, String relativeFilePath) {
        String norm = relativeFilePath.replace('\\', '/');
        String prefix = null;
        if (norm.startsWith("src/main/java/")) prefix = "src/main/java/";
        else if (norm.startsWith("src/test/java/")) prefix = "src/test/java/";
        if (prefix == null) return;

        String withoutRoot = norm.substring(prefix.length());
        int lastSlash = withoutRoot.lastIndexOf('/');
        if (lastSlash > 0) {
            String expectedPkg = withoutRoot.substring(0, lastSlash).replace('/', '.');
            cu.setPackageDeclaration(expectedPkg);
        }
    }

    private void alignTopLevelPublicType(CompilationUnit cu, String expectedTypeName) {
        for (TypeDeclaration<?> type : cu.getTypes()) {
            if (type.isPublic() && !type.getNameAsString().equals(expectedTypeName)) {
                type.setName(expectedTypeName);
                break;
            }
        }
    }

    private void healCommonImports(CompilationUnit cu) {
        String code = cu.toString();
        Map<String, String> commonTypes = Map.ofEntries(
                // Java standard library
                Map.entry("Objects", "java.util.Objects"),
                Map.entry("List", "java.util.List"),
                Map.entry("ArrayList", "java.util.ArrayList"),
                Map.entry("Map", "java.util.Map"),
                Map.entry("HashMap", "java.util.HashMap"),
                Map.entry("Set", "java.util.Set"),
                Map.entry("Optional", "java.util.Optional"),
                Map.entry("UUID", "java.util.UUID"),
                Map.entry("SQLException", "java.sql.SQLException"),
                Map.entry("Connection", "java.sql.Connection"),
                Map.entry("DriverManager", "java.sql.DriverManager"),
                Map.entry("PreparedStatement", "java.sql.PreparedStatement"),
                Map.entry("ResultSet", "java.sql.ResultSet"),
                // Spring Framework
                Map.entry("Service", "org.springframework.stereotype.Service"),
                Map.entry("Repository", "org.springframework.stereotype.Repository"),
                Map.entry("Component", "org.springframework.stereotype.Component"),
                Map.entry("Value", "org.springframework.beans.factory.annotation.Value"),
                Map.entry("Autowired", "org.springframework.beans.factory.annotation.Autowired"),
                // SLF4J
                Map.entry("Logger", "org.slf4j.Logger"),
                Map.entry("LoggerFactory", "org.slf4j.LoggerFactory"),
                // JUnit 5 & Mockito
                Map.entry("Test", "org.junit.jupiter.api.Test"),
                Map.entry("BeforeEach", "org.junit.jupiter.api.BeforeEach"),
                Map.entry("ExtendWith", "org.junit.jupiter.api.extension.ExtendWith"),
                Map.entry("Mock", "org.mockito.Mock"),
                Map.entry("InjectMocks", "org.mockito.InjectMocks"),
                Map.entry("MockitoExtension", "org.mockito.junit.jupiter.MockitoExtension")
        );
        addMissingImports(cu, code, commonTypes);
    }


    private void healProjectImports(CompilationUnit cu, Path repoPath) {
        Path mainJava = repoPath.resolve("src/main/java");
        if (!Files.exists(mainJava)) return;

        Map<String, String> projectTypes = new HashMap<>();
        try (Stream<Path> walk = Files.walk(mainJava)) {
            walk.filter(p -> p.toString().endsWith(".java")).forEach(p -> {
                String rel = mainJava.relativize(p).toString().replace('\\', '/');
                if (rel.endsWith(".java") && rel.contains("/")) {
                    String fqn = rel.substring(0, rel.length() - 5).replace('/', '.');
                    String simple = fqn.substring(fqn.lastIndexOf('.') + 1);
                    projectTypes.putIfAbsent(simple, fqn);
                }
            });
        } catch (Exception ignored) {
        }
        addMissingImports(cu, cu.toString(), projectTypes);
    }

    private void addMissingImports(CompilationUnit cu, String code, Map<String, String> typeMap) {
        String currentPkg = cu.getPackageDeclaration()
                .map(pd -> pd.getNameAsString())
                .orElse("");
        typeMap.forEach((simpleName, fqn) -> {
            String targetPkg = fqn.contains(".") ? fqn.substring(0, fqn.lastIndexOf('.')) : "";
            if (currentPkg.equals(targetPkg)) return;
            boolean used = code.matches("(?s).*\\b" + simpleName + "\\b.*");
            boolean imported = cu.getImports().stream()
                    .anyMatch(i -> i.getNameAsString().equals(fqn)
                            || (i.isAsterisk() && fqn.startsWith(i.getNameAsString() + ".")));
            if (used && !imported) {
                cu.addImport(fqn);
            }
        });
    }

    private String stripJavaExtension(String fileName) {
        return fileName.endsWith(".java") ? fileName.substring(0, fileName.length() - 5) : fileName;
    }

    private String extractCodeBlock(String raw) {
        if (raw == null) return "";
        String trimmed = raw.trim();
        int start = trimmed.indexOf("```");
        if (start != -1) {
            int lineBreak = trimmed.indexOf('\n', start);
            int end = trimmed.lastIndexOf("```");
            if (lineBreak != -1 && end > lineBreak) {
                return trimmed.substring(lineBreak + 1, end).trim();
            }
        }
        return trimmed;
    }
    
    @SuppressWarnings("rawtypes")
    private void promoteAndDeduplicateNestedTypes(CompilationUnit cu, Path repoPath) {
        if (repoPath == null) return;
        Path mainJava = repoPath.resolve("src/main/java");
        if (!Files.exists(mainJava)) return;

        // 1. Collect all non-private method signature type names in this file
        java.util.Set<String> exposedTypeNames = cu.findAll(com.github.javaparser.ast.body.MethodDeclaration.class).stream()
                .filter(m -> !m.isPrivate())
                .flatMap(m -> m.findAll(com.github.javaparser.ast.type.ClassOrInterfaceType.class).stream())
                .map(com.github.javaparser.ast.type.ClassOrInterfaceType::getNameAsString)
                .collect(Collectors.toSet());

        // 2. Derive dynamic "<basePkg>.model" directory from current package
        String pkg = cu.getPackageDeclaration().map(pd -> pd.getNameAsString()).orElse("com.example.model");
        String[] parts = pkg.split("\\.");
        String basePkg = parts.length >= 3 ? String.join(".", parts[0], parts[1], parts[2]) : pkg;
        String modelPkg = basePkg.endsWith(".model") ? basePkg : basePkg + ".model";

        java.util.List<TypeDeclaration> toPromote = cu.findAll(TypeDeclaration.class).stream()
                .filter(t -> !t.isTopLevelType() && !t.isPrivate() && exposedTypeNames.contains(t.getNameAsString()))
                .toList();

        for (TypeDeclaration<?> nested : toPromote) {
            String typeName = nested.getNameAsString();
            try {
                Path modelDir = mainJava.resolve(modelPkg.replace('.', '/'));
                Files.createDirectories(modelDir);
                Path sharedFile = modelDir.resolve(typeName + ".java");
                if (!Files.exists(sharedFile)) {
                    nested.setPublic(true);
                    nested.setStatic(false);
                    String neededImports = cu.getImports().stream()
                            .filter(imp -> nested.toString().matches("(?s).*\\b" + imp.getName().getIdentifier() + "\\b.*"))
                            .map(Object::toString)
                            .collect(Collectors.joining());
                    Files.writeString(sharedFile, "package " + modelPkg + ";\n\n" + neededImports + "\n" + nested + "\n",
                            java.nio.charset.StandardCharsets.UTF_8);
                }
                nested.remove();
                cu.findAll(com.github.javaparser.ast.type.ClassOrInterfaceType.class).stream()
                        .filter(t -> typeName.equals(t.getNameAsString()) && t.getScope().isPresent())
                        .forEach(com.github.javaparser.ast.type.ClassOrInterfaceType::removeScope);
            } catch (Exception ignored) {
            }
        }
    }

}
