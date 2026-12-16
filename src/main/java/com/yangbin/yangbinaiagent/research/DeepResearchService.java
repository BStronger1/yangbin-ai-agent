package com.yangbin.yangbinaiagent.research;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.itextpdf.kernel.font.PdfFont;
import com.itextpdf.kernel.font.PdfFontFactory;
import com.itextpdf.kernel.pdf.PdfDocument;
import com.itextpdf.kernel.pdf.PdfWriter;
import com.itextpdf.layout.Document;
import com.itextpdf.layout.element.Paragraph;
import com.yangbin.yangbinaiagent.rag.CitationVerifier;
import com.yangbin.yangbinaiagent.rag.CitationVerifier.EvidenceChunk;
import com.yangbin.yangbinaiagent.rag.ClaimGroundingVerifier;
import com.yangbin.yangbinaiagent.runtime.AgentEventBus;
import com.yangbin.yangbinaiagent.runtime.AgentRuntimeEvent;
import com.yangbin.yangbinaiagent.security.PromptInjectionGuard;
import com.yangbin.yangbinaiagent.security.UserContext;
import com.yangbin.yangbinaiagent.storage.AccountStorageRegistry;
import com.yangbin.yangbinaiagent.storage.WalSegmentedStore;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Multi-round bounded Deep Research planner, injection-sanitized synthesizer, and claim verifier. */
@Service
public class DeepResearchService {
    public static final int MAX_DEPTH = 2;
    public static final int MAX_BRANCHES = 6;
    private static final ObjectMapper JSON = new ObjectMapper();

    public record EvidenceInput(String id, String source, String text, boolean untrusted) {}

    public record ResearchNode(String nodeId, int depth, String subQuery, List<String> citationIds,
                               String findingSummary, int blockedInjections) {}

    public record EvidenceRow(String claim, List<String> citationIds, String status,
                              double supportScore, List<String> contradictions) {}

    public record ResearchSession(String sessionId, String ownerId, String topic, int maxDepth,
                                  int maxBranches, String status, List<ResearchNode> tree,
                                  List<EvidenceRow> evidenceMatrix, int crossSourceContradictions,
                                  int blockedInjections, double faithfulnessScore,
                                  String reportMarkdown, long createdAtMs) {}

    private final AccountStorageRegistry.Namespace<ResearchSession> store;
    private final ClaimGroundingVerifier verifier;
    private final PromptInjectionGuard injectionGuard;
    private final AgentEventBus events;

    @Autowired
    public DeepResearchService(AccountStorageRegistry registry, ClaimGroundingVerifier verifier,
                               PromptInjectionGuard injectionGuard, AgentEventBus events) {
        this.verifier = verifier != null ? verifier : new ClaimGroundingVerifier(new CitationVerifier());
        this.injectionGuard = injectionGuard != null ? injectionGuard : new PromptInjectionGuard();
        this.events = events;
        this.store = registry.register("deep-research", new WalSegmentedStore.Codec<>() {
            @Override
            public String encode(String owner, ResearchSession value) throws IOException {
                return JSON.writeValueAsString(new Envelope(owner, value));
            }

            @Override
            public ResearchSession decode(String owner, String json) throws IOException {
                var node = JSON.readTree(json);
                if (!owner.equals(node.path("owner").textValue())) throw new IOException("Foreign research session");
                return JSON.treeToValue(node.required("value"), ResearchSession.class);
            }

            @Override
            public String key(ResearchSession value) { return value.sessionId(); }

            @Override
            public long timestampMs(ResearchSession value) { return value.createdAtMs(); }
        }, 128);
    }

    private record Envelope(String owner, ResearchSession value) {}

    public ResearchSession runResearch(String topic, List<String> subQueries, List<EvidenceInput> sources,
                                       String draftSynthesis, Integer requestedDepth, Integer requestedBranches) {
        String owner = UserContext.current().id();
        if (topic == null || topic.isBlank() || topic.length() > 500) {
            throw new IllegalArgumentException("研究主题需为 1–500 字符");
        }
        int depth = requestedDepth == null ? MAX_DEPTH : Math.max(1, Math.min(requestedDepth, MAX_DEPTH));
        int branches = requestedBranches == null ? 4 : Math.max(1, Math.min(requestedBranches, MAX_BRANCHES));

        List<EvidenceInput> cleanSources = sources == null ? List.of() : sources;
        if (cleanSources.isEmpty()) throw new IllegalArgumentException("深度研究至少需要 1 份参考证据");

        List<EvidenceChunk> chunks = new ArrayList<>();
        int totalBlocked = 0;
        StringBuilder sanitizedAppendix = new StringBuilder();
        for (int i = 0; i < cleanSources.size(); i++) {
            EvidenceInput src = cleanSources.get(i);
            String cid = String.valueOf(i + 1);
            String safeText = Objects.toString(src.text(), "");
            if (src.untrusted()) {
                var inspection = injectionGuard.inspect("mcp", safeText);
                if (inspection.detected()) {
                    totalBlocked += inspection.findings().size();
                    safeText = inspection.sanitizedText();
                }
                sanitizedAppendix.append(injectionGuard.wrapUntrusted("mcp", src.source(), safeText)).append('\n');
            }
            chunks.add(new EvidenceChunk(cid, Objects.toString(src.source(), "source-" + cid), safeText));
        }

        List<String> queries = (subQueries == null || subQueries.isEmpty())
                ? List.of(topic.trim() + " 核心事实", topic.trim() + " 数值与矛盾核查")
                : subQueries.stream().filter(q -> q != null && !q.isBlank()).limit(branches).toList();

        List<ResearchNode> tree = new ArrayList<>();
        for (int i = 0; i < queries.size(); i++) {
            int curDepth = Math.min(depth, (i < 2 ? 1 : 2));
            String q = queries.get(i).trim();
            List<String> matchedIds = new ArrayList<>();
            for (EvidenceChunk chunk : chunks) {
                matchedIds.add(chunk.id());
            }
            String summary = "围绕「" + q + "」检索 " + matchedIds.size() + " 条证据"
                    + (totalBlocked > 0 ? "（已拦截潜在注入）" : "");
            tree.add(new ResearchNode("n" + (i + 1), curDepth, q, List.copyOf(matchedIds), summary, totalBlocked));
        }

        String reportBody = (draftSynthesis == null || draftSynthesis.isBlank())
                ? synthesizeDefault(topic.trim(), chunks)
                : draftSynthesis.trim();
        ClaimGroundingVerifier.Report claimReport = verifier.verify(reportBody, chunks);

        List<EvidenceRow> matrix = claimReport.claims().stream()
                .map(c -> new EvidenceRow(c.claimText(), c.citationIds(), c.status().name(),
                        c.supportScore(), c.contradictionDetails()))
                .toList();

        StringBuilder md = new StringBuilder();
        md.append("# 深度研究报告 · ").append(topic.trim()).append("\n\n");
        md.append("## 研究结论（带引用核验）\n").append(reportBody).append("\n\n");
        md.append("## 证据矩阵与交叉矛盾\n");
        for (EvidenceRow row : matrix) {
            md.append("- **[").append(row.status()).append("]** ").append(row.claim())
                    .append(" `refs=").append(row.citationIds()).append("`\n");
        }
        if (!claimReport.crossDocumentContradictions().isEmpty()) {
            md.append("\n### 跨来源矛盾告警\n");
            for (var c : claimReport.crossDocumentContradictions()) {
                md.append("- ").append(c.entityKey()).append(" / ").append(c.metricOrAspect())
                        .append(": 来源 [").append(c.sourceAId()).append("]=").append(c.valueA())
                        .append(" vs 来源 [").append(c.sourceBId()).append("]=").append(c.valueB()).append('\n');
            }
        }

        ResearchSession session = new ResearchSession(
                UUID.randomUUID().toString(),
                owner,
                topic.trim(),
                depth,
                branches,
                "COMPLETED",
                List.copyOf(tree),
                List.copyOf(matrix),
                claimReport.crossDocumentContradictions().size(),
                totalBlocked,
                claimReport.faithfulnessScore(),
                md.toString(),
                System.currentTimeMillis()
        );
        store.open(owner).append(session);
        if (events != null) {
            events.publish(new AgentRuntimeEvent(null, null, session.sessionId(), owner,
                    AgentRuntimeEvent.Workspace.WORK, AgentRuntimeEvent.Stage.TELEMETRY,
                    AgentRuntimeEvent.EventType.CLAIM_GROUNDING_VERIFIED, AgentRuntimeEvent.Status.SUCCEEDED,
                    session.createdAtMs(), Map.of("count", matrix.size())));
        }
        return session;
    }

    public List<ResearchSession> list() {
        return store.open(UserContext.current().id()).records().reversed();
    }

    public ResearchSession get(String sessionId) {
        return store.open(UserContext.current().id()).get(sessionId).orElseThrow(NoSuchElementException::new);
    }

    public byte[] export(String sessionId, String format) throws IOException {
        ResearchSession session = get(sessionId);
        return switch (format == null ? "md" : format.toLowerCase(Locale.ROOT)) {
            case "md", "markdown" -> session.reportMarkdown().getBytes(StandardCharsets.UTF_8);
            case "docx" -> renderDocx(session);
            case "pdf" -> renderPdf(session);
            default -> throw new IllegalArgumentException("仅支持 md / docx / pdf 导出");
        };
    }

    private static String synthesizeDefault(String topic, List<EvidenceChunk> chunks) {
        StringBuilder sb = new StringBuilder();
        for (EvidenceChunk c : chunks) {
            sb.append(c.source()).append("：").append(c.content().lines().findFirst().orElse(topic))
                    .append(" [").append(c.id()).append("]。");
        }
        return sb.toString();
    }

    private static byte[] renderDocx(ResearchSession session) throws IOException {
        var out = new ByteArrayOutputStream();
        try (var doc = new XWPFDocument()) {
            var h = doc.createParagraph().createRun();
            h.setBold(true);
            h.setFontSize(14);
            h.setText("深度研究报告 · " + session.topic());
            for (String line : session.reportMarkdown().lines().toList()) {
                var r = doc.createParagraph().createRun();
                r.setText(line);
            }
            doc.write(out);
        }
        return out.toByteArray();
    }

    private static byte[] renderPdf(ResearchSession session) throws IOException {
        var out = new ByteArrayOutputStream();
        try (var doc = new Document(new PdfDocument(new PdfWriter(out)))) {
            PdfFont font;
            try { font = PdfFontFactory.createFont("STSong-Light", "UniGB-UCS2-H"); }
            catch (IOException | RuntimeException ignored) { font = PdfFontFactory.createFont(); }
            doc.setFont(font);
            final PdfFont activeFont = font;
            for (String line : session.reportMarkdown().lines().toList()) {
                StringBuilder safe = new StringBuilder();
                line.codePoints().forEach(cp -> {
                    if (cp <= 0xffff && activeFont.containsGlyph(cp)) safe.appendCodePoint(cp);
                    else safe.append('?');
                });
                doc.add(new Paragraph(safe.toString()).setFontSize(11));
            }
        }
        return out.toByteArray();
    }
}
