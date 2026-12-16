package com.yangbin.yangbinaiagent.memory;

import java.util.*;
import java.util.regex.Pattern;

/**
 * Deterministic entity canonicalization and alias registry for Knowledge Graph construction.
 */
public final class EntityAliasResolver {
    private static final Pattern CAMEL = Pattern.compile("([a-z])([A-Z])");
    private static final Pattern VERSION_SUFFIX = Pattern.compile(
            "(?i)(?:[._/:-]+(?:old|new|v\\d+|deprecated|previous|current|legacy)|旧版|新版|历史|当前)$");
    private static final Pattern DELIMS = Pattern.compile("[._/:-]+");
    private static final Pattern SPACES = Pattern.compile("\\s+");

    private final Map<String, String> aliasToCanon = new LinkedHashMap<>();
    private final Map<String, Set<String>> canonToAliases = new LinkedHashMap<>();

    public static String canonicalize(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String expanded = CAMEL.matcher(raw.strip()).replaceAll("$1 $2");
        String stripped = VERSION_SUFFIX.matcher(expanded).replaceAll("");
        String cleaned = DELIMS.matcher(stripped.toLowerCase(Locale.ROOT)).replaceAll(" ");
        return SPACES.matcher(cleaned).replaceAll(" ").strip();
    }

    public String register(String mention) {
        return register(mention, null);
    }

    public String register(String mention, String explicitCanon) {
        if (mention == null || mention.isBlank()) {
            return "";
        }
        String raw = mention.strip();
        String norm = canonicalize(raw);
        if (norm.isEmpty()) {
            return "";
        }
        String canon = (explicitCanon != null && !explicitCanon.isBlank())
                ? canonicalize(explicitCanon)
                : aliasToCanon.getOrDefault(norm, norm);
        aliasToCanon.put(norm, canon);
        aliasToCanon.put(raw.toLowerCase(Locale.ROOT), canon);
        canonToAliases.computeIfAbsent(canon, k -> new LinkedHashSet<>()).add(raw);
        return canon;
    }

    public String resolve(String mention) {
        if (mention == null || mention.isBlank()) {
            return "";
        }
        String raw = mention.strip();
        String norm = canonicalize(raw);
        return aliasToCanon.getOrDefault(norm,
                aliasToCanon.getOrDefault(raw.toLowerCase(Locale.ROOT), norm));
    }

    public Map<String, Set<String>> allAliases() {
        Map<String, Set<String>> copy = new LinkedHashMap<>();
        canonToAliases.forEach((k, v) -> copy.put(k, Set.copyOf(v)));
        return Collections.unmodifiableMap(copy);
    }
}
