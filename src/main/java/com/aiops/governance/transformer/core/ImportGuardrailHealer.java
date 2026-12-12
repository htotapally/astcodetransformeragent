package com.aiops.governance.transformer.core;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.ImportDeclaration;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class ImportGuardrailHealer {

    private ImportGuardrailHealer() {}

    /**
     * Normalizes non-SLF4J Logger/LoggerFactory imports (such as ch.qos.logback.classic.Logger
     * or java.util.logging.Logger) to org.slf4j.* and removes duplicate simple-name imports
     * that cause "reference to Logger is ambiguous" compilation errors.
     */
    public static void normalizeAndDeduplicate(CompilationUnit cu, Map<String, String> canonicalTypes) {
        if (cu == null) {
            return;
        }

        // 1. Rewrite any non-canonical package imports to the PostgreSQL-configured canonical FQN
        for (ImportDeclaration imp : cu.getImports()) {
            if (imp.isAsterisk() || imp.isStatic()) {
                continue;
            }
            String simpleName = imp.getName().getIdentifier();
            String canonicalFqn = canonicalTypes.get(simpleName);
            if (canonicalFqn != null && !canonicalFqn.equals(imp.getNameAsString())) {
                imp.setName(canonicalFqn);
            }
        }

        // 2. Remove duplicate imports sharing the same simple class name
        Set<String> seenSimpleNames = new HashSet<>();
        List<ImportDeclaration> duplicates = new ArrayList<>();
        for (ImportDeclaration imp : cu.getImports()) {
            if (imp.isAsterisk() || imp.isStatic()) {
                continue;
            }
            if (!seenSimpleNames.add(imp.getName().getIdentifier())) {
                duplicates.add(imp);
            }
        }
        duplicates.forEach(cu::remove);
    }

}
