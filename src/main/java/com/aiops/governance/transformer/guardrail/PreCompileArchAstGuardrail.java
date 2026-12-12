// ast-code-transformer-agent/src/main/java/com/aiops/governance/transformer/guardrail/PreCompileArchAstGuardrail.java
package com.aiops.governance.transformer.guardrail;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.StaticJavaParser;


public final class PreCompileArchAstGuardrail {

    private static final Set<String> FORBIDDEN_FIELD_ANNOTATIONS = Set.of("Value", "Autowired", "Inject");
    private static final Set<String> OBJECT_METHODS = Set.of("equals", "hashCode", "toString");

    
    JavaParser parser = new JavaParser(
            new ParserConfiguration().setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21)
    );
   
    private PreCompileArchAstGuardrail() {}

    public record GuardrailOutcome(String repairedCode, List<String> violations) {}

    
    public static GuardrailOutcome sanitizeAndValidate(Path repoPath, String relativePath, String javaCode) {
        if (relativePath == null || !relativePath.endsWith(".java")) {
            return new GuardrailOutcome(javaCode, List.of());
        }
        CompilationUnit cu;
        try {
            cu = StaticJavaParser.parse(javaCode);
        } catch (Exception e) {
            return new GuardrailOutcome(javaCode, List.of("[PRE-ARCH][PARSE] Failed to parse Java AST: " + e.getMessage()));
        }

        // Repair 1: Rewrite mis-scoped top-level repo types (e.g., LegacyOrderReportService.OrderSummary -> OrderSummary + import)
        Map<String, String> repoTopLevelTypes = discoverTopLevelRepoTypes(repoPath);
        rewriteMisScopedTopLevelTypes(cu, repoTopLevelTypes);

        // Repair 2: Strip invalid @Override annotations when class neither extends a superclass nor implements an interface
        stripInvalidOverrides(cu);

        String repairedCode = cu.toString();

        // Only enforce main-layer ArchUnit rules on src/main/java
        if (!relativePath.startsWith("src/main/java/")) {
            return new GuardrailOutcome(repairedCode, List.of());
        }

        List<String> violations = validateMainAst(relativePath, cu);
        return new GuardrailOutcome(repairedCode, violations);
    }

    private static Map<String, String> discoverTopLevelRepoTypes(Path repoPath) {
        Map<String, String> types = new HashMap<>();
        if (repoPath == null) return types;
        Path mainSrc = repoPath.resolve("src/main/java");
        if (!Files.isDirectory(mainSrc)) return types;

        try (Stream<Path> walk = Files.walk(mainSrc)) {
            walk.filter(p -> p.toString().endsWith(".java")).forEach(p -> {
                try {
                    String rel = mainSrc.relativize(p).toString().replace('\\', '/');
                    if (rel.endsWith(".java")) {
                        String fqcn = rel.substring(0, rel.length() - 5).replace('/', '.');
                        int lastDot = fqcn.lastIndexOf('.');
                        if (lastDot > 0) {
                            String simpleName = fqcn.substring(lastDot + 1);
                            types.put(simpleName, fqcn);
                        }
                    }
                } catch (Exception ignored) {}
            });
        } catch (Exception ignored) {}
        return types;
    }
    private static void rewriteMisScopedTopLevelTypes(CompilationUnit cu, Map<String, String> repoTypes) {
        if (repoTypes.isEmpty()) return;
        String currentPkg = cu.getPackageDeclaration().map(p -> p.getNameAsString()).orElse("");

        for (ClassOrInterfaceType type : cu.findAll(ClassOrInterfaceType.class)) {
            if (type.getScope().isPresent()) {
                String simpleName = type.getNameAsString();
                String scopeStr = type.getScope().get().asString();
                String actualFqcn = repoTypes.get(simpleName);
                if (actualFqcn != null && !actualFqcn.equals(scopeStr + "." + simpleName)) {
                    type.removeScope();
                    ensureImport(cu, currentPkg, actualFqcn);
                }
            }
        }

        for (ObjectCreationExpr oce : cu.findAll(ObjectCreationExpr.class)) {
            ClassOrInterfaceType type = oce.getType();
            if (type.getScope().isPresent()) {
                String simpleName = type.getNameAsString();
                String scopeStr = type.getScope().get().asString();
                String actualFqcn = repoTypes.get(simpleName);
                if (actualFqcn != null && !actualFqcn.equals(scopeStr + "." + simpleName)) {
                    type.removeScope();
                    ensureImport(cu, currentPkg, actualFqcn);
                }
            }
        }
    }

    private static void ensureImport(CompilationUnit cu, String currentPkg, String fqcn) {
        int lastDot = fqcn.lastIndexOf('.');
        String targetPkg = lastDot > 0 ? fqcn.substring(0, lastDot) : "";
        if (targetPkg.equals(currentPkg)) return;
        boolean alreadyImported = cu.getImports().stream()
                .anyMatch(i -> !i.isAsterisk() && i.getNameAsString().equals(fqcn));
        if (!alreadyImported) {
            cu.addImport(fqcn);
        }
    }

    private static void stripInvalidOverrides(CompilationUnit cu) {
        for (ClassOrInterfaceDeclaration cls : cu.findAll(ClassOrInterfaceDeclaration.class)) {
            if (cls.getExtendedTypes().isEmpty() && cls.getImplementedTypes().isEmpty()) {
                for (MethodDeclaration m : cls.getMethods()) {
                    if (!OBJECT_METHODS.contains(m.getNameAsString())) {
                        m.getAnnotationByName("Override").ifPresent(Node::remove);
                    }
                }
            }
        }
    }

    private static List<String> validateMainAst(String relativePath, CompilationUnit cu) {
        List<String> violations = new ArrayList<>();
        String pkg = cu.getPackageDeclaration().map(p -> p.getNameAsString()).orElse("");

        for (FieldDeclaration field : cu.findAll(FieldDeclaration.class)) {
            field.getAnnotations().forEach(ann -> {
                if (FORBIDDEN_FIELD_ANNOTATIONS.contains(ann.getName().getIdentifier())) {
                    String fieldName = field.getVariables().isEmpty() ? "<unknown>" : field.getVariable(0).getNameAsString();
                    violations.add("[PRE-ARCH][JAVA-DI-001] Forbidden field annotation @" + ann.getName()
                            + " on field '" + fieldName + "'. Move to constructor parameters.");
                }
            });
        }
        for (VariableDeclarationExpr localVar : cu.findAll(VariableDeclarationExpr.class)) {
            localVar.getAnnotations().forEach(ann -> {
                if (FORBIDDEN_FIELD_ANNOTATIONS.contains(ann.getName().getIdentifier())) {
                    violations.add("[PRE-ARCH][JAVA-DI-001] Invalid local variable annotation @" + ann.getName()
                            + ". Place @Value only on constructor parameters.");
                }
            });
        }

        for (FieldAccessExpr fa : cu.findAll(FieldAccessExpr.class)) {
            String expr = fa.toString();
            if ("System.out".equals(expr) || "System.err".equals(expr)) {
                violations.add("[PRE-ARCH][JAVA-RES-003] Forbidden standard stream access: " + expr + ". Use SLF4J Logger.");
            }
        }
        for (MethodCallExpr mc : cu.findAll(MethodCallExpr.class)) {
            if ("printStackTrace".equals(mc.getNameAsString())) {
                violations.add("[PRE-ARCH][JAVA-RES-003] Forbidden e.printStackTrace() call. Use SLF4J Logger.");
            }
        }

        for (ClassOrInterfaceDeclaration cls : cu.findAll(ClassOrInterfaceDeclaration.class)) {
            boolean isService = cls.isAnnotationPresent("Service");
            boolean isRepo = cls.isAnnotationPresent("Repository");

            if (isService) {
                boolean hasJdbcImport = cu.getImports().stream()
                        .map(i -> i.getNameAsString())
                        .anyMatch(imp -> imp.startsWith("java.sql.")
                                || imp.startsWith("javax.sql.")
                                || imp.startsWith("org.springframework.jdbc."));
                if (hasJdbcImport) {
                    violations.add("[PRE-ARCH][JAVA-DB-002] @Service class '" + cls.getNameAsString()
                            + "' must not import JDBC/SQL packages (java.sql.*, javax.sql.*, org.springframework.jdbc.*).");
                }
                boolean hasParameterizedCtor = cls.getConstructors().stream()
                        .anyMatch(c -> !c.getParameters().isEmpty());
                if (!hasParameterizedCtor) {
                    violations.add("[PRE-ARCH][JAVA-DI-001] @Service class '" + cls.getNameAsString()
                            + "' must declare a constructor with collaborator parameters.");
                }
            }

            if (isRepo && (!pkg.contains(".repository") || !cls.getNameAsString().endsWith("Repository"))) {
                violations.add("[PRE-ARCH][JAVA-DB-002] @Repository class '" + cls.getNameAsString()
                        + "' must reside in a '..repository..' package and end with 'Repository'.");
            }
        }
        return violations;
    }

    private static GuardrailOutcome validateCSharpInvariants(Path repoPath, String relativePath, String generatedCode) {
        List<String> violations = new ArrayList<>();
        if (repoPath != null && relativePath.equalsIgnoreCase("Program.cs")) {
            Path origPath = repoPath.resolve(relativePath);
            if (Files.isRegularFile(origPath)) {
                try {
                    String orig = Files.readString(origPath);
                    for (String invariant : List.of("AddInteractiveServerComponents", "AddInteractiveServerRenderMode", "MapMcpRoutes")) {
                        boolean inOrig = orig.lines().anyMatch(l -> l.contains(invariant) && !l.trim().startsWith("//"));
                        boolean inGen = generatedCode.lines().anyMatch(l -> l.contains(invariant) && !l.trim().startsWith("//"));
                        if (inOrig && !inGen) {
                            violations.add("[PRE-ARCH][DOTNET-INVARIANT] Regression blocked: '" + invariant + "' was removed or commented out in Program.cs.");
                        }
                    }
                } catch (Exception ignored) {}
            }
        }
        return new GuardrailOutcome(generatedCode, violations);
    }
}