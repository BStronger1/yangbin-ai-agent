package com.yangbin.yangbinaiagent.work;

import com.itextpdf.kernel.font.PdfFont;
import com.itextpdf.kernel.font.PdfFontFactory;
import com.itextpdf.kernel.pdf.PdfDocument;
import com.itextpdf.kernel.pdf.PdfWriter;
import com.itextpdf.layout.Document;
import com.itextpdf.layout.element.Paragraph;
import org.apache.poi.xwpf.usermodel.XWPFDocument;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Render only an authorized snapshot. Do not attach original knowledge chunks or raw task materials. */
public final class WorkDagDocumentExporter {
    private WorkDagDocumentExporter() {}
    private record Section(String heading, String content) {}

    private static List<Section> sections(WorkDagRun run) {
        List<Section> sections = new ArrayList<>();
        String title = WorkDagMarkdownExporter.safe(run.prompt(), run).lines().findFirst().orElse("Work DAG");
        sections.add(new Section("任务 · " + title.substring(0, title.offsetByCodePoints(0, Math.min(100, title.codePointCount(0, title.length())))),
                "执行摘要 · " + run.status() + " · " + run.nodes().size() + " 个节点 · " + run.durationMs() + " ms"));
        boolean rawResearch = run.nodes().stream().anyMatch(n -> "researcher".equals(n.role())
                && !n.evidence().isEmpty() && Objects.equals(run.result(), n.output()));
        String result = rawResearch ? "检索资料原文不导出" : Objects.toString(run.result(), "暂无正文");
        sections.add(new Section("协作成果", WorkDagMarkdownExporter.safe(result, run)));
        for (var node : run.nodes()) {
            String output = "researcher".equals(node.role()) && !node.evidence().isEmpty()
                    ? "检索到 " + node.evidence().size() + " 条资料（原文不导出）" : Objects.toString(node.output(), "—");
            sections.add(new Section(WorkDagMarkdownExporter.safe(node.id(), run) + " · " + node.role() + " · " + node.status(),
                    WorkDagMarkdownExporter.safe(output, run)));
        }
        StringBuilder reviews = new StringBuilder();
        for (var review : run.reviews()) reviews.append(Instant.ofEpochMilli(review.timestampMs())).append(" · ")
                .append(WorkDagMarkdownExporter.safe(review.nodeId(), run)).append(review.approved() ? " 通过" : " 终止")
                .append(review.edited() ? "（已修订）" : "").append("：")
                .append(WorkDagMarkdownExporter.safe(review.decisionNote(), run)).append('\n');
        sections.add(new Section("人工审阅记录", reviews.isEmpty() ? "暂无审阅记录" : reviews.toString()));
        return sections;
    }

    public static byte[] docx(WorkDagRun run) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var doc = new XWPFDocument()) {
            for (Section section : sections(run)) {
                var heading = doc.createParagraph().createRun();
                heading.setBold(true); heading.setFontSize(14); heading.setColor("334785"); heading.setText(section.heading());
                var body = doc.createParagraph().createRun();
                for (String line : section.content().lines().toList()) { body.setText(line); body.addBreak(); }
            }
            doc.write(bytes);
        }
        return bytes.toByteArray();
    }

    public static byte[] pdf(WorkDagRun run) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var doc = new Document(new PdfDocument(new PdfWriter(bytes)))) {
            PdfFont font;
            try { font = PdfFontFactory.createFont("STSong-Light", "UniGB-UCS2-H"); }
            catch (IOException | RuntimeException missingCMap) { font = PdfFontFactory.createFont(); }
            doc.setFont(font);
            for (Section section : sections(run)) {
                doc.add(new Paragraph(printable(font, section.heading())).setFontSize(15));
                doc.add(new Paragraph(printable(font, section.content())).setFontSize(11));
            }
        }
        return bytes.toByteArray();
    }

    private static String printable(PdfFont font, String text) {
        StringBuilder out = new StringBuilder();
        text.codePoints().forEach(c -> {
            if (c == '\n' || c <= 0xffff && font.containsGlyph(c)) out.appendCodePoint(c);
            else out.append("[U+").append(Integer.toHexString(c)).append(']');
        });
        return out.toString();
    }
}
