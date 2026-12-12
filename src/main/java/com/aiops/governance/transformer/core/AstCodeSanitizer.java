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
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Component
public class AstCodeSanitizer {

    private final JavaParser javaParser = new JavaParser(
            new ParserConfiguration().setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21)
    );

    public record SanitizeResult(boolean valid, String code, String error) {}

    private final CanonicalImportRegistry importRegistry;

    @org.springframework.beans.factory.annotation.Autowired
    public AstCodeSanitizer(CanonicalImportRegistry importRegistry) {
        this.importRegistry = importRegistry;
    }

    public AstCodeSanitizer() {
        this(new CanonicalImportRegistry(Map.of(
            "Logger", "org.slf4j.Logger",
            "LoggerFactory", "org.slf4j.LoggerFactory"
        )));
    }
    
    @Observed(name = "ast.sanitizer", contextualName = "ast-code-sanitizer")
    public SanitizeResult validateAndSanitize(String rawResponse, String relativeFilePath, Path repoPath) {
        String extracted = extractCodeBlock(rawResponse);
        if (extracted.isBlank()) {
            return new SanitizeResult(false, null, "LLM response contained no code block or empty output.");
        }
        if (relativeFilePath != null && relativeFilePath.toLowerCase().endsWith(".cs")) {
            return validateCSharp(extracted);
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
            ImportGuardrailHealer.normalizeAndDeduplicate(cu, importRegistry.getCanonicalTypes());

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
        addMissingImports(cu, cu.toString(), importRegistry.getCanonicalTypes());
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


    private SanitizeResult validateCSharp(String code) {
        if (code.contains("<<<<<<< ") || code.contains(">>>>>>> ")) {
            return new SanitizeResult(false, null, "C# output contains unresolved git merge conflict markers.");
        }
        if (code.matches("(?s).*//\\s*\\.\\.\\.\\s*(rest|existing|unchanged|omitted).*")) {
            return new SanitizeResult(false, null, "C# output contains truncated placeholder comments instead of complete code.");
        }
        int braces = 0, parens = 0, brackets = 0;
        boolean inLineComment = false, inBlockComment = false, inString = false, inChar = false, inVerbatim = false;
        for (int i = 0; i < code.length(); i++) {
            char c = code.charAt(i);
            char next = (i + 1 < code.length()) ? code.charAt(i + 1) : '\0';
            if (inLineComment) { if (c == '\n') inLineComment = false; continue; }
            if (inBlockComment) { if (c == '*' && next == '/') { inBlockComment = false; i++; } continue; }
            if (inVerbatim) {
                if (c == '"' && next == '"') { i++; continue; }
                if (c == '"') inVerbatim = false;
                continue;
            }
            if (inString) {
                if (c == '\\') { i++; continue; }
                if (c == '"') inString = false;
                continue;
            }
            if (inChar) {
                if (c == '\\') { i++; continue; }
                if (c == '\'') inChar = false;
                continue;
            }
            if (c == '/' && next == '/') { inLineComment = true; i++; continue; }
            if (c == '/' && next == '*') { inBlockComment = true; i++; continue; }
            if (c == '@' && next == '"') { inVerbatim = true; i++; continue; }
            if (c == '"') { inString = true; continue; }
            if (c == '\'') { inChar = true; continue; }
            if (c == '{') braces++;
            else if (c == '}') { if (--braces < 0) return new SanitizeResult(false, null, "C# syntax error: unmatched closing '}'"); }
            else if (c == '(') parens++;
            else if (c == ')') { if (--parens < 0) return new SanitizeResult(false, null, "C# syntax error: unmatched closing ')'"); }
            else if (c == '[') brackets++;
            else if (c == ']') { if (--brackets < 0) return new SanitizeResult(false, null, "C# syntax error: unmatched closing ']'"); }
        }
        if (braces != 0 || parens != 0 || brackets != 0) {
            return new SanitizeResult(false, null, String.format("C# syntax error: unbalanced delimiters (braces=%d, parens=%d, brackets=%d)", braces, parens, brackets));
        }
        return new SanitizeResult(true, code, null);
    }
}