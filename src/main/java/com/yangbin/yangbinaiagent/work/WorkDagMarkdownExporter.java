package com.yangbin.yangbinaiagent.work;

import com.yangbin.yangbinaiagent.rag.CitationVerifier;
import com.yangbin.yangbinaiagent.security.PiiGuardService;

import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/** Pure, deterministic export of an already authorized snapshot. Never reads files or calls a model. */
public final class WorkDagMarkdownExporter {
    private static final Set<String> TERMINAL = Set.of("SUCCEEDED", "PARTIAL_FAILED", "FAILED", "CANCELLED");
    private static final Set<String> MODALITIES = Set.of("text", "table", "figure", "image", "ocr", "pdf");
    private static final PiiGuardService REDACTOR = redactor();
    private static final Pattern CREDENTIAL = Pattern.compile(
            "(?i)(?:[\\\"']?(?:api[ _-]?key|access[ _-]?token|refresh[ _-]?token|token|authorization|password|passwd|secret|client[ _-]?secret|owner[ _-]?id|account[ _-]?id|密钥|密码)[\\\"']?\\s*[:=：]\\s*)(?:\\\"[^\\\"]*\\\"|'[^']*'|(?:Bearer|Basic)\\s+[^\\s,;，；}]+|[^\\s,;，；}]+)");
    private static final Pattern QUOTED_PATH = Pattern.compile(
            "[\\\"'`](?:[A-Za-z]:[\\\\/]|\\\\\\\\|/(?!/)|file:/)[^\\\"'`\\r\\n]*[\\\"'`]");
    private static final Pattern PATH = Pattern.compile(
            "(?i)(?:file:/+|[A-Za-z]:[\\\\/]|\\\\\\\\)[^\\s\\\"'`<>|，；。]+|(?<![A-Za-z0-9:/])/(?!/)[^\\s\\\"'`<>|，；。]+(?:/[^\\s\\\"'`<>|，；。]*)?");
    private static final Pattern URL = Pattern.compile("(?i)\\b(?:https?|ftp)://[^\\s<>\\\"'`]+", Pattern.UNICODE_CASE);
    private static final Pattern ACCOUNT_ID = Pattern.compile("(?i)(?<![A-Za-z0-9])[a-f0-9]{32}(?![A-Za-z0-9])");

    private WorkDagMarkdownExporter() {}

    public static String render(WorkDagRun run) {
        Objects.requireNonNull(run, "run");
        boolean terminal = TERMINAL.contains(run.status()) && run.activeNodeCount() == 0;
        boolean complete = terminal && "SUCCEEDED".equals(run.status());
        var out = new StringBuilder("# Work DAG 报告\n\n## 运行概览\n\n");
        out.append("- 运行状态：").append(cell(run.status(), run)).append(terminal ? "（已结束）" : "（仍在运行）").append('\n');
        out.append("- 总耗时：").append(Math.max(0, run.durationMs())).append(" ms\n");
        out.append("- 节点耗时合计：").append(Math.max(0, run.serialDurationMs())).append(" ms\n");
        out.append("- 并行耗时收益估算：").append(Math.max(0, run.serialDurationMs() - run.durationMs())).append(" ms\n\n");
        out.append("> 估算口径：max(0, 各节点当前/最近一次尝试耗时之和 − 本次运行墙钟耗时)。墙钟含等待和检查点开销；局部重试仍使用原运行起点，节点耗时不累计旧尝试。此值不是实测串行对照，也不代表模型质量提升。运行中数值为当前快照。\n\n");

        out.append("## 报告正文\n\n");
        String revised = successfulOutput(run, "reviser");
        String draft = successfulOutput(run, "synthesizer");
        String body = !revised.isBlank() ? revised : !draft.isBlank() ? draft : Objects.toString(run.result(), "");
        if (body.isBlank()) {
            out.append("当前尚无可用综合正文；运行状态为 ").append(cell(run.status(), run)).append("，未生成完成报告。\n\n");
        } else {
            String version = !revised.isBlank() ? "最新有效修订正文" : !draft.isBlank() ? "综合正文" : "阶段正文（未产出综合节点正文）";
            out.append("> ").append(version).append(complete ? "。" : "；当前任务未完整成功，仅展示已有产出，不代表最终完成。")
                    .append("\n\n").append(safe(body, run)).append("\n\n");
        }

        out.append("## 引用质检报告\n\n");
        out.append("- 定点修订已触发（revisionTriggered）：").append(run.revisionTriggered() ? "是" : "否").append('\n');
        run.nodes().stream().filter(n -> "reviser".equals(n.role())).findFirst()
                .ifPresent(n -> out.append("- 修订节点状态：").append(cell(n.status(), run)).append('\n'));
        out.append('\n');
        if (run.verification() == null && run.initialVerification() == null) {
            out.append("引用质检尚未产出；faithfulnessScore、已引用句数、支撑句数、未支撑句数与表格错绑计数均为未知，不填写为零。\n\n");
        } else {
            out.append("| 轮次 | faithfulnessScore | 已引用句数 (citedSentenceCount) | 支撑句数 (supportedSentenceCount) | 未支撑句数 | 无效引用数 | 表格错绑计数 |\n")
                    .append("| --- | ---: | ---: | ---: | ---: | ---: | ---: |\n");
            certificate(out, "首轮", run.initialVerification());
            certificate(out, terminal ? "最终" : "当前（尚非最终）", run.verification());
            out.append('\n');
            var report = run.verification() != null ? run.verification() : run.initialVerification();
            if (!items(report.ungroundedSentences()).isEmpty()) {
                out.append("### 未支撑句（脱敏）\n\n");
                for (String sentence : report.ungroundedSentences()) out.append("- ").append(cell(sentence, run)).append('\n');
                out.append('\n');
            }
        }
        out.append("> 质检证书来自确定性 CitationVerifier：检查引用与资料的词项、数值及表格行列绑定，不是对外部事实正确性的保证。最终指标仅针对最后一次已完成质检的正文；修订失败时保留首轮结果。脱敏可能改变展示文本，以上分数仍对应脱敏前受检正文。\n\n");

        out.append("## 引用资料附录\n\n");
        var sources = new LinkedHashSet<CitationVerifier.EvidenceChunk>();
        for (var node : run.nodes()) if ("researcher".equals(node.role()) && "SUCCEEDED".equals(node.status())) sources.addAll(node.evidence());
        if (sources.isEmpty()) out.append("researcher 节点尚无可用引用资料，未补造来源。\n\n");
        else {
            out.append("| 资料编号 | 标题（脱敏） | 页码 | 模态 |\n| --- | --- | --- | --- |\n");
            List<CitationVerifier.EvidenceChunk> citedEvidence = citationEvidence(run);
            int supplemental = 0;
            for (var source : sources) {
                int index = citedEvidence.indexOf(source);
                String number = index >= 0 ? "[资料" + (index + 1) + "]" : "补充资料 R" + (++supplemental) + "（未纳入受检正文）";
                String title = safe(source.source(), run).strip();
                if (title.isBlank()) title = "资料标题未提供";
                String modality = MODALITIES.contains(Objects.toString(source.modality(), "")) ? source.modality() : "未提供";
                out.append("| ").append(number).append(" | ").append(escapeCell(title)).append(" | ")
                        .append(source.pageNo() > 0 ? source.pageNo() : "未提供").append(" | ").append(modality).append(" |\n");
            }
            out.append("\n资料编号沿用最后受检正文的祖先证据列表顺序（尚无质检时使用综合节点的祖先证据顺序）；未参与的来源另列补充资料。仅导出 researcher 的来源元数据，不复制资料原文或内部标识。\n\n");
        }

        out.append("## 多角色节点执行账本\n\n| 节点 ID | 角色 | 状态 | 尝试次数 | 耗时 ms |\n| --- | --- | --- | ---: | ---: |\n");
        for (var node : run.nodes()) out.append("| ").append(cell(node.id(), run)).append(" | ").append(cell(node.role(), run))
                .append(" | ").append(cell(node.status(), run)).append(" | ").append(Math.max(0, node.attempts()))
                .append(" | ").append(Math.max(0, node.durationMs())).append(" |\n");
        if (!run.reviews().isEmpty()) {
            out.append("\n## 人工审阅记录\n\n");
            for (var review : run.reviews()) out.append("- ").append(cell(review.nodeId(), run))
                    .append(review.approved() ? " 通过：" : " 终止：").append(cell(review.decisionNote(), run)).append('\n');
        }
        out.append("\n导出仅包含本次授权快照的报告、脱敏来源与执行指标；敏感字段和资料原始内容不列入附录。\n");
        return out.toString();
    }

    private static void certificate(StringBuilder out, String label, CitationVerifier.Report report) {
        out.append("| ").append(label).append(" | ");
        if (report == null) { out.append("未产出 | 未知 | 未知 | 未知 | 未知 | 未知 |\n"); return; }
        long misbound = items(report.evidenceSpans()).stream().filter(Objects::nonNull).mapToLong(s -> items(s.misboundTableClaims()).size()).sum();
        out.append(Double.isFinite(report.faithfulnessScore()) ? String.format(Locale.ROOT, "%.4f", report.faithfulnessScore()) : "未知")
                .append(" | ").append(report.citedSentenceCount()).append(" | ").append(report.supportedSentenceCount())
                .append(" | ").append(items(report.ungroundedSentences()).size()).append(" | ").append(items(report.invalidCitations()).size())
                .append(" | ").append(misbound).append(" |\n");
    }

    private static String successfulOutput(WorkDagRun run, String role) {
        return run.nodes().stream().filter(n -> role.equals(n.role()) && "SUCCEEDED".equals(n.status()))
                .map(n -> Objects.toString(n.output(), "")).filter(s -> !s.isBlank()).findFirst().orElse("");
    }
    /** Mirrors the verifier/reviser context's ancestor-only evidence ordering, including custom DAGs. */
    private static List<CitationVerifier.EvidenceChunk> citationEvidence(WorkDagRun run) {
        var byId = new LinkedHashMap<String, WorkDagRun.NodeSnapshot>();
        run.nodes().forEach(node -> byId.put(node.id(), node));
        WorkDagRun.NodeSnapshot target = null;
        for (String role : List.of("reviser", "verifier", "synthesizer")) {
            target = run.nodes().stream().filter(n -> role.equals(n.role()) && "SUCCEEDED".equals(n.status())).findFirst().orElse(null);
            if (target != null) break;
        }
        if (target == null) return List.of();
        var ancestors = new LinkedHashSet<String>();
        var pending = new java.util.ArrayDeque<>(target.dependsOn());
        while (!pending.isEmpty()) {
            String id = pending.removeFirst();
            if (ancestors.add(id) && byId.containsKey(id)) pending.addAll(byId.get(id).dependsOn());
        }
        var evidence = new LinkedHashSet<CitationVerifier.EvidenceChunk>();
        for (var node : run.nodes()) if (ancestors.contains(node.id()) && "SUCCEEDED".equals(node.status())) evidence.addAll(node.evidence());
        return List.copyOf(evidence);
    }
    private static <T> List<T> items(List<T> values) { return values == null ? List.of() : values; }
    private static PiiGuardService redactor() {
        var guard = new PiiGuardService(); guard.setMode("redact"); guard.setOutboundEnabled(true); return guard;
    }
    private static String cell(String value, WorkDagRun run) { return escapeCell(safe(value, run)); }
    private static String escapeCell(String value) {
        return value.replace("\\", "\\\\").replace("|", "\\|").replace("\n", " ").replace("`", "\\`")
                .replace("[", "\\[").replace("]", "\\]").replace("*", "\\*").replace("_", "\\_");
    }
    static String safe(String value, WorkDagRun run) {
        String text = Objects.toString(value, "").replace("\r\n", "\n").replace('\r', '\n');
        text = REDACTOR.inspectOutbound(text).sanitizedText();
        text = CREDENTIAL.matcher(text).replaceAll("[凭据已脱敏]");
        // Links are not required for provenance; omit destinations to avoid leaking signed URLs or loading remote images.
        text = URL.matcher(text).replaceAll("[链接已脱敏]");
        text = QUOTED_PATH.matcher(text).replaceAll("[路径已脱敏]");
        text = PATH.matcher(text).replaceAll("[路径已脱敏]");
        text = ACCOUNT_ID.matcher(text).replaceAll("[账号已脱敏]");
        if (run.ownerId() != null && !run.ownerId().isBlank()) text = text.replace(run.ownerId(), "[账号已脱敏]");
        return text.replaceAll("[\\p{Cntrl}&&[^\\n\\t]]", "").replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
