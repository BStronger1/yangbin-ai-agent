package com.yangbin.yangbinaiagent.memory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Compiles {@link MemoryService.Item} collections into provenance-carrying {@link KnowledgeTriple}s
 * with deterministic entity alias merging and temporal supersession tracking.
 */
public final class KnowledgeGraphBuilder {
    public record KnowledgeGraphSnapshot(
            List<KnowledgeTriple> triples,
            Map<String, Set<String>> aliases,
            int activeTripleCount,
            int supersededTripleCount,
            Map<String, Integer> relationCounts
    ) {}

    private static final List<Map.Entry<String, Pattern>> RELATION_PATTERNS = List.of(
            Map.entry("DEPENDS_ON", Pattern.compile("(?i)\\b([A-Za-z0-9_.-]+)\\s+(?:depends on|routes via|requires)\\s+([A-Za-z0-9_.-]+)")),
            Map.entry("CAUSES", Pattern.compile("(?i)\\b([A-Za-z0-9_.-]+)\\s+(?:triggers|causes|caused|yields|produces)\\s+([A-Za-z0-9_.-]+)")),
            Map.entry("MITIGATES", Pattern.compile("(?i)\\b([A-Za-z0-9_.-]+)\\s+(?:stabilizes|mitigates|resolves)\\s+([A-Za-z0-9_.-]+)")),
            Map.entry("USES", Pattern.compile("(?i)\\b([A-Za-z0-9_.-]+)\\s+(?:uses|binds endpoint|caches)\\s+([A-Za-z0-9_.-]+)")),
            Map.entry("SUPERSEDED_BY", Pattern.compile("(?i)\\b(?:migrated|upgraded from|replaced)\\s+([A-Za-z0-9_.-]+)\\s+to\\s+(?:active\\s+)?([A-Za-z0-9_.-]+)"))
    );

    public KnowledgeGraphSnapshot build(List<MemoryService.Item> items) {
        if (items == null || items.isEmpty()) {
            return new KnowledgeGraphSnapshot(List.of(), Map.of(), 0, 0, Map.of());
        }
        EntityAliasResolver resolver = new EntityAliasResolver();
        HmmemLiteGraph graph = new HmmemLiteGraph();
        HmmemLiteGraph.Summary base = graph.analyze(items);

        Map<String, MemoryService.Item> byId = new LinkedHashMap<>();
        for (MemoryService.Item item : items) {
            if (item != null && item.id != null) {
                byId.put(item.id, item);
            }
        }

        Map<String, String> supersededMap = new LinkedHashMap<>();
        Map<String, List<String>> nodeEntities = new LinkedHashMap<>();
        for (HmmemLiteGraph.Node node : base.nodes()) {
            if (node.supersededBy() != null) {
                supersededMap.put(node.id(), node.supersededBy());
            }
            List<String> resolved = new ArrayList<>();
            String keyCanon = resolver.register(node.key());
            if (!keyCanon.isEmpty()) {
                resolved.add(keyCanon);
            }
            for (String e : node.entities()) {
                String c = resolver.register(e);
                if (!c.isEmpty() && !resolved.contains(c)) {
                    resolved.add(c);
                }
            }
            nodeEntities.put(node.id(), resolved);
        }

        Map<String, KnowledgeTriple> triples = new LinkedHashMap<>();
        for (MemoryService.Item item : items) {
            if (item == null || item.id == null) {
                continue;
            }
            String sup = item.supersededBy != null ? item.supersededBy : supersededMap.get(item.id);
            String status = sup != null ? "SUPERSEDED" : "ACTIVE";
            String tValid = item.factUpdatedAt != null ? item.factUpdatedAt
                    : (item.updatedAt != null ? item.updatedAt : Objects.toString(item.createdAt, ""));
            String body = Objects.toString(item.key, "") + " " + Objects.toString(item.content, "");

            for (var entry : RELATION_PATTERNS) {
                Matcher m = entry.getValue().matcher(body);
                while (m.find()) {
                    String subj = resolver.register(m.group(1));
                    String obj = resolver.register(m.group(2));
                    if (subj.isEmpty() || obj.isEmpty() || subj.equals(obj)) {
                        continue;
                    }
                    String tid = tripleId(subj, entry.getKey(), obj, item.id);
                    triples.putIfAbsent(tid, new KnowledgeTriple(
                            tid, subj, entry.getKey(), obj, tValid, sup, item.id, 0.90, status));
                }
            }

            List<String> ents = nodeEntities.getOrDefault(item.id, List.of());
            if (ents.size() >= 2) {
                String anchor = ents.get(0);
                for (int i = 1; i < ents.size(); i++) {
                    String other = ents.get(i);
                    if (!anchor.equals(other)) {
                        String tid = tripleId(anchor, "ENTITY", other, item.id);
                        triples.putIfAbsent(tid, new KnowledgeTriple(
                                tid, anchor, "ENTITY", other, tValid, sup, item.id, 0.75, status));
                    }
                }
            }
        }

        int active = 0;
        int superseded = 0;
        Map<String, Integer> relCounts = new LinkedHashMap<>();
        for (KnowledgeTriple t : triples.values()) {
            relCounts.merge(t.relation(), 1, Integer::sum);
            if (t.isActive()) {
                active++;
            } else {
                superseded++;
            }
        }
        return new KnowledgeGraphSnapshot(
                List.copyOf(triples.values()),
                resolver.allAliases(),
                active,
                superseded,
                Collections.unmodifiableMap(relCounts)
        );
    }

    private static String tripleId(String subj, String rel, String obj, String evidenceId) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((subj + "|" + rel + "|" + obj + "|" + evidenceId).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
