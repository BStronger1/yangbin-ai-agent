package com.yangbin.yangbinaiagent.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.security.PiiGuardService;
import com.yangbin.yangbinaiagent.security.UserContext;
import com.yangbin.yangbinaiagent.storage.AccountStorageRegistry;
import com.yangbin.yangbinaiagent.storage.WalSegmentedStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Three-tier hierarchical memory (Session / Project / Global Persona) with Obsidian Vault & JSON-LD sync. */
@Service
public class MemoryHierarchyService {
    private static final ObjectMapper JSON = new ObjectMapper();
    public static final int MAX_VAULT_BYTES = 256 * 1024;

    public enum Tier { SESSION, PROJECT, GLOBAL_PERSONA }

    public record HierarchicalMemory(String memoryId, String ownerId, String projectId, String sourceTurnId,
                                     Tier tier, String key, String summary, double salience, boolean pinned,
                                     List<String> tags, long createdAtMs, long updatedAtMs) {}

    private final AccountStorageRegistry.Namespace<HierarchicalMemory> store;

    @Autowired
    public MemoryHierarchyService(AccountStorageRegistry registry) {
        this.store = registry.register("memory-hierarchy", new WalSegmentedStore.Codec<>() {
            @Override
            public String encode(String owner, HierarchicalMemory value) throws IOException {
                return JSON.writeValueAsString(new Envelope(owner, value));
            }

            @Override
            public HierarchicalMemory decode(String owner, String json) throws IOException {
                var node = JSON.readTree(json);
                if (!owner.equals(node.path("owner").textValue())) throw new IOException("Foreign hierarchy frame");
                return JSON.treeToValue(node.required("value"), HierarchicalMemory.class);
            }

            @Override
            public String key(HierarchicalMemory value) { return value.memoryId(); }

            @Override
            public long timestampMs(HierarchicalMemory value) { return value.updatedAtMs(); }
        }, 512);
    }

    private record Envelope(String owner, HierarchicalMemory value) {}

    public HierarchicalMemory upsert(String projectId, String sourceTurnId, Tier tier, String key,
                                       String summary, double salience, List<String> tags) {
        String owner = UserContext.current().id();
        if (key == null || key.isBlank() || summary == null || summary.isBlank()) {
            throw new IllegalArgumentException("记忆键与摘要不能为空");
        }
        Tier effectiveTier = tier == null ? Tier.SESSION : tier;
        String cleanProject = effectiveTier == Tier.GLOBAL_PERSONA ? "global"
                : (projectId == null || projectId.isBlank() ? "default" : projectId.trim());
        long now = System.currentTimeMillis();
        var item = new HierarchicalMemory(UUID.randomUUID().toString(), owner, cleanProject,
                Objects.toString(sourceTurnId, "turn-manual").trim(), effectiveTier,
                key.trim(), summary.trim(), Math.max(0.0, Math.min(1.0, salience)), false,
                tags == null ? List.of() : List.copyOf(tags), now, now);
        store.open(owner).append(item);
        return item;
    }

    public HierarchicalMemory promote(String memoryId, Tier targetTier) {
        String owner = UserContext.current().id();
        HierarchicalMemory existing = get(memoryId);
        if (targetTier == null) throw new IllegalArgumentException("Target tier required");
        String nextProject = targetTier == Tier.GLOBAL_PERSONA ? "global" : existing.projectId();
        var updated = new HierarchicalMemory(existing.memoryId(), owner, nextProject, existing.sourceTurnId(),
                targetTier, existing.key(), existing.summary(), Math.min(1.0, existing.salience() + 0.15),
                existing.pinned(), existing.tags(), existing.createdAtMs(), System.currentTimeMillis());
        store.open(owner).append(updated);
        return updated;
    }

    public HierarchicalMemory togglePin(String memoryId, boolean pinned) {
        String owner = UserContext.current().id();
        HierarchicalMemory existing = get(memoryId);
        var updated = new HierarchicalMemory(existing.memoryId(), owner, existing.projectId(), existing.sourceTurnId(),
                existing.tier(), existing.key(), existing.summary(), pinned ? 1.0 : existing.salience(),
                pinned, existing.tags(), existing.createdAtMs(), System.currentTimeMillis());
        store.open(owner).append(updated);
        return updated;
    }

    public List<HierarchicalMemory> list(String projectId, Tier tierFilter) {
        String owner = UserContext.current().id();
        return store.open(owner).records().reversed().stream()
                .filter(m -> tierFilter == null || m.tier() == tierFilter)
                .filter(m -> projectId == null || projectId.isBlank() || m.tier() == Tier.GLOBAL_PERSONA || projectId.equals(m.projectId()))
                .toList();
    }

    public HierarchicalMemory get(String memoryId) {
        if (memoryId == null || memoryId.isBlank()) throw new IllegalArgumentException("Memory ID required");
        return store.open(UserContext.current().id()).get(memoryId).orElseThrow(NoSuchElementException::new);
    }

    public String exportObsidianVault(String projectId) {
        List<HierarchicalMemory> items = list(projectId, null);
        PiiGuardService guard = new PiiGuardService();
        guard.setMode("redact");
        guard.setOutboundEnabled(true);
        StringBuilder sb = new StringBuilder();
        for (HierarchicalMemory item : items) {
            String safeSummary = guard.inspectOutbound(item.summary()).sanitizedText();
            String safeKey = guard.inspectOutbound(item.key()).sanitizedText();
            sb.append("---\n")
                    .append("id: ").append(item.memoryId()).append('\n')
                    .append("tier: ").append(item.tier().name()).append('\n')
                    .append("project: ").append(item.projectId()).append('\n')
                    .append("sourceTurn: ").append(item.sourceTurnId()).append('\n')
                    .append("pinned: ").append(item.pinned()).append('\n')
                    .append("salience: ").append(String.format(Locale.ROOT, "%.2f", item.salience())).append('\n')
                    .append("---\n")
                    .append("# ").append(safeKey).append("\n")
                    .append(safeSummary).append("\n\n");
        }
        return sb.toString();
    }

    public String exportJsonLd(String projectId) {
        List<HierarchicalMemory> items = list(projectId, null);
        PiiGuardService guard = new PiiGuardService();
        guard.setMode("redact");
        guard.setOutboundEnabled(true);
        List<Map<String, Object>> graphNodes = items.stream().map(m -> Map.<String, Object>of(
                "@id", "urn:yangbin:memory:" + m.memoryId(),
                "@type", "HierarchicalMemory",
                "tier", m.tier().name(),
                "project", m.projectId(),
                "sourceTurnId", m.sourceTurnId(),
                "pinned", m.pinned(),
                "key", guard.inspectOutbound(m.key()).sanitizedText(),
                "summary", guard.inspectOutbound(m.summary()).sanitizedText()
        )).toList();
        try {
            return JSON.writerWithDefaultPrettyPrinter().writeValueAsString(Map.of(
                    "@context", Map.of("@vocab", "https://schema.org/", "tier", "urn:yangbin:tier"),
                    "@graph", graphNodes
            ));
        } catch (IOException e) {
            throw new IllegalStateException("Cannot serialize JSON-LD", e);
        }
    }

    public List<HierarchicalMemory> importObsidianVault(String projectId, String vaultMarkdown) {
        if (vaultMarkdown == null || vaultMarkdown.isBlank()) throw new IllegalArgumentException("Vault 内容不能为空");
        if (vaultMarkdown.getBytes(StandardCharsets.UTF_8).length > MAX_VAULT_BYTES) {
            throw new IllegalArgumentException("Vault 导入内容超过 256 KB 限制");
        }
        if (vaultMarkdown.contains("../") || vaultMarkdown.contains("..\\")) {
            throw new IllegalArgumentException("拒绝含路径穿越字符的 Vault 导入");
        }
        List<HierarchicalMemory> imported = new ArrayList<>();
        String[] blocks = vaultMarkdown.split("(?m)^---\\s*$");
        for (int i = 1; i + 1 < blocks.length; i += 2) {
            String meta = blocks[i];
            String body = blocks[i + 1].trim();
            Tier tier = meta.contains("tier: GLOBAL_PERSONA") ? Tier.GLOBAL_PERSONA
                    : meta.contains("tier: PROJECT") ? Tier.PROJECT : Tier.SESSION;
            String turn = "vault-import";
            for (String line : meta.split("\\R")) {
                if (line.startsWith("sourceTurn:")) turn = line.substring("sourceTurn:".length()).trim();
            }
            String[] bodyLines = body.split("\\R", 2);
            String title = bodyLines[0].replaceFirst("^#+\\s*", "").trim();
            String summary = bodyLines.length > 1 ? bodyLines[1].trim() : title;
            if (!title.isEmpty() && !summary.isEmpty()) {
                imported.add(upsert(projectId, turn, tier, title, summary, 0.75, List.of("vault")));
            }
        }
        if (imported.isEmpty()) throw new IllegalArgumentException("未解析到有效 Obsidian Frontmatter 记忆条目");
        return List.copyOf(imported);
    }
}
