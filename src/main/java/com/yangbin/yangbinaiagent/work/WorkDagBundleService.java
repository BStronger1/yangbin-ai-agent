package com.yangbin.yangbinaiagent.work;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** Validates, digests, exports, and imports visual Work DAG workflow bundles (fail-closed on cycles/tampering). */
@Service
public class WorkDagBundleService {
    public static final String FORMAT_VERSION = "yangbin-workflow-v1";
    private static final Set<String> MODEL_TIERS = Set.of("economy", "balanced", "pro");
    private static final ObjectMapper JSON = new ObjectMapper();

    public record VisualNodeSpec(String id, String role, List<String> dependsOn, String skillId,
                                 int x, int y, String modelTier, double maxUsdBudget, boolean hitlCheckpoint) {
        public VisualNodeSpec {
            dependsOn = dependsOn == null ? List.of() : List.copyOf(dependsOn);
            modelTier = (modelTier == null || modelTier.isBlank()) ? "balanced" : modelTier.trim().toLowerCase(Locale.ROOT);
            if (!MODEL_TIERS.contains(modelTier)) throw new IllegalArgumentException("不支持的节点模型档位: " + modelTier);
            if (!Double.isFinite(maxUsdBudget) || maxUsdBudget < 0.0 || maxUsdBudget > 5.0) {
                throw new IllegalArgumentException("单节点预算必须处于 0.00–5.00 USD");
            }
            if (x < 0 || x > 4000 || y < 0 || y > 4000) {
                throw new IllegalArgumentException("画布坐标超出有效边界 [0, 4000]");
            }
        }
    }

    public record WorkflowBundle(String formatVersion, String name, String description,
                                 List<VisualNodeSpec> nodes, String bundleSha256, long exportedAtMs) {}

    public record ValidationSummary(boolean valid, List<String> topologicalOrder, int layerCount,
                                    int hitlCount, double totalBudgetCap, String bundleSha256) {}

    public ValidationSummary validate(String name, String description, List<VisualNodeSpec> specs) {
        List<WorkDagNode> ordered = toPlan(specs).validate();
        List<VisualNodeSpec> cleanSpecs = specs.stream()
                .map(s -> new VisualNodeSpec(s.id(), s.role(), s.dependsOn(), s.skillId(), s.x(), s.y(),
                        s.modelTier(), s.maxUsdBudget(), s.hitlCheckpoint()))
                .toList();
        int hitlCount = (int) cleanSpecs.stream().filter(VisualNodeSpec::hitlCheckpoint).count();
        double totalBudget = Math.round(cleanSpecs.stream().mapToDouble(VisualNodeSpec::maxUsdBudget).sum() * 10000.0) / 10000.0;
        int layers = computeLayerCount(ordered);
        String sha = digest(cleanName(name), cleanDescription(description), cleanSpecs);
        return new ValidationSummary(true, ordered.stream().map(WorkDagNode::id).toList(), layers, hitlCount, totalBudget, sha);
    }

    public WorkflowBundle exportBundle(String name, String description, List<VisualNodeSpec> specs) {
        String safeName = cleanName(name);
        String safeDesc = cleanDescription(description);
        ValidationSummary summary = validate(safeName, safeDesc, specs);
        List<VisualNodeSpec> cleanSpecs = List.copyOf(specs);
        return new WorkflowBundle(FORMAT_VERSION, safeName, safeDesc, cleanSpecs, summary.bundleSha256(), System.currentTimeMillis());
    }

    public WorkflowBundle importBundle(WorkflowBundle bundle) {
        if (bundle == null || !FORMAT_VERSION.equals(bundle.formatVersion())) {
            throw new IllegalArgumentException("不支持的工作流包版本");
        }
        String safeName = cleanName(bundle.name());
        String safeDesc = cleanDescription(bundle.description());
        ValidationSummary summary = validate(safeName, safeDesc, bundle.nodes());
        if (bundle.bundleSha256() != null && !bundle.bundleSha256().isBlank()
                && !summary.bundleSha256().equalsIgnoreCase(bundle.bundleSha256().trim())) {
            throw new IllegalArgumentException("工作流包 SHA-256 摘要校验失败（疑似篡改）");
        }
        return new WorkflowBundle(FORMAT_VERSION, safeName, safeDesc, List.copyOf(bundle.nodes()),
                summary.bundleSha256(), bundle.exportedAtMs() > 0 ? bundle.exportedAtMs() : System.currentTimeMillis());
    }

    public WorkDagPlan toPlan(List<VisualNodeSpec> specs) {
        if (specs == null || specs.isEmpty()) throw new IllegalArgumentException("工作流节点不能为空");
        List<WorkDagNode> dagNodes = new ArrayList<>();
        Set<String> pauseIds = new LinkedHashSet<>();
        for (VisualNodeSpec spec : specs) {
            if (spec == null) throw new IllegalArgumentException("工作流节点不能为空");
            dagNodes.add(new WorkDagNode(spec.id(), spec.role(), spec.dependsOn(), spec.skillId()));
            if (spec.hitlCheckpoint()) pauseIds.add(spec.id());
        }
        WorkDagPlan plan = new WorkDagPlan(dagNodes, pauseIds);
        plan.validate();
        return plan;
    }

    private static int computeLayerCount(List<WorkDagNode> ordered) {
        Map<String, Integer> depth = new HashMap<>();
        int max = 0;
        for (WorkDagNode n : ordered) {
            int d = 1;
            for (String dep : n.dependsOn()) {
                d = Math.max(d, depth.getOrDefault(dep, 1) + 1);
            }
            depth.put(n.id(), d);
            max = Math.max(max, d);
        }
        return max;
    }

    private static String cleanName(String name) {
        String safe = name == null ? "" : name.replaceAll("[\\r\\n]+", " ").trim();
        if (safe.isEmpty() || safe.length() > 80) throw new IllegalArgumentException("工作流名称需为 1–80 字符");
        return safe;
    }

    private static String cleanDescription(String desc) {
        if (desc == null) return "";
        String safe = desc.trim();
        if (safe.length() > 300) throw new IllegalArgumentException("工作流描述不能超过 300 字符");
        return safe;
    }

    private static String digest(String name, String description, List<VisualNodeSpec> nodes) {
        try {
            byte[] bytes = JSON.writeValueAsBytes(new DigestPayload(FORMAT_VERSION, name, description, nodes));
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (JsonProcessingException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("Cannot hash workflow bundle", e);
        }
    }

    private record DigestPayload(String formatVersion, String name, String description, List<VisualNodeSpec> nodes) {}
}
