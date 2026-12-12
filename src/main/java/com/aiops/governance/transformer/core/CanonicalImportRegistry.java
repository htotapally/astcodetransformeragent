package com.aiops.governance.transformer.core;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Component
public class CanonicalImportRegistry {

    private static final Logger log = LoggerFactory.getLogger(CanonicalImportRegistry.class);

    private final JdbcTemplate jdbcTemplate;
    private final String profile;
    private final Set<String> allowedGroups;
    private final Duration cacheTtl;

    private volatile Map<String, String> cachedImports = Collections.emptyMap();
    private volatile Instant lastLoadedAt = Instant.EPOCH;

    @Autowired
    public CanonicalImportRegistry(
            JdbcTemplate jdbcTemplate,
            @Value("${aiops.sanitizer.profile:default}") String profile,
            @Value("${aiops.sanitizer.groups:}") String groupsCsv,
            @Value("${aiops.sanitizer.cache-ttl-seconds:300}") long cacheTtlSeconds) {
        this.jdbcTemplate = jdbcTemplate;
        this.profile = profile;
        this.allowedGroups = Arrays.stream(groupsCsv.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
        this.cacheTtl = Duration.ofSeconds(cacheTtlSeconds);
    }

    /** Fallback constructor for standalone unit tests without a database. */
    public CanonicalImportRegistry(Map<String, String> staticFallback) {
        this.jdbcTemplate = null;
        this.profile = "static";
        this.allowedGroups = Set.of();
        this.cacheTtl = Duration.ofDays(365);
        this.cachedImports = Map.copyOf(staticFallback);
        this.lastLoadedAt = Instant.now();
    }

    public Map<String, String> getCanonicalTypes() {
        if (jdbcTemplate != null && Duration.between(lastLoadedAt, Instant.now()).compareTo(cacheTtl) > 0) {
            refresh();
        }
        return cachedImports;
    }

    public synchronized void refresh() {
        if (jdbcTemplate == null) {
            return;
        }
        try {
            Map<String, String> loaded = new LinkedHashMap<>();
            jdbcTemplate.query(
                """
                SELECT import_group, simple_name, fqn
                FROM ast_canonical_imports
                WHERE profile IN ('default', ?)
                  AND enabled = TRUE
                ORDER BY profile = 'default' DESC, import_group ASC, simple_name ASC
                """,
                rs -> {
                    String group = rs.getString("import_group");
                    if (allowedGroups.isEmpty() || allowedGroups.contains(group)) {
                        loaded.put(rs.getString("simple_name"), rs.getString("fqn"));
                    }
                },
                profile
            );
            this.cachedImports = Collections.unmodifiableMap(loaded);
            this.lastLoadedAt = Instant.now();
            log.info("[SANITIZER] Loaded {} canonical import rules from PostgreSQL (profile={}, groups={})",
                    loaded.size(), profile, allowedGroups.isEmpty() ? "ALL" : allowedGroups);
        } catch (Exception e) {
            log.warn("[SANITIZER] Failed to load ast_canonical_imports from PostgreSQL, retaining {} cached entries: {}",
                    cachedImports.size(), e.getMessage());
        }
    }
}
