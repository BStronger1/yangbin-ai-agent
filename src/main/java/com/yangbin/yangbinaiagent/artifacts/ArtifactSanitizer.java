package com.yangbin.yangbinaiagent.artifacts;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** Fail-closed content validator, surgical patcher, and line-diff calculator for interactive artifacts. */
public final class ArtifactSanitizer {
    public static final int MAX_CONTENT_BYTES = 256 * 1024;
    public static final int MAX_TITLE_CHARS = 120;

    private static final List<Rule> FORBIDDEN_HTML_RULES = List.of(
            new Rule("external_script", Pattern.compile("(?is)<script\\b[^>]*\\bsrc\\s*="), "禁止加载外部脚本 (script src)"),
            new Rule("nested_frame", Pattern.compile("(?is)<(?:iframe|frame|object|embed)\\b"), "禁止嵌套 iframe/object/embed"),
            new Rule("network_fetch", Pattern.compile("(?i)\\b(?:fetch|XMLHttpRequest|WebSocket|EventSource)\\b"), "禁止沙箱内网络外发 API"),
            new Rule("beacon", Pattern.compile("(?i)\\bnavigator\\s*\\.\\s*sendBeacon\\b"), "禁止 sendBeacon 外发"),
            new Rule("parent_escape", Pattern.compile("(?i)\\b(?:window|globalThis|self)\\s*\\.\\s*(?:parent|top|opener)\\b"), "禁止访问宿主窗口 parent/top/opener"),
            new Rule("js_uri", Pattern.compile("(?i)javascript\\s*:"), "禁止 javascript: 伪协议"),
            new Rule("data_html_uri", Pattern.compile("(?i)data\\s*:\\s*text/html"), "禁止 data:text/html 嵌入"),
            new Rule("inline_event_handler", Pattern.compile("(?is)<[^>]+\\bon(?:load|error|click|mouseover|mouseenter|focus|blur|input|submit)\\s*="), "禁止内联 DOM 事件属性 on*=")
    );

    private record Rule(String code, Pattern pattern, String message) {}

    public enum Kind {
        HTML, SVG, MERMAID, CHART_JSON, MARKDOWN;

        public static Kind parse(String raw) {
            if (raw == null || raw.isBlank()) throw new IllegalArgumentException("Artifact kind required");
            return switch (raw.trim().toUpperCase(Locale.ROOT)) {
                case "HTML" -> HTML;
                case "SVG" -> SVG;
                case "MERMAID" -> MERMAID;
                case "CHART_JSON", "CHART-JSON", "CHART" -> CHART_JSON;
                case "MARKDOWN", "MD" -> MARKDOWN;
                default -> throw new IllegalArgumentException("Unsupported artifact kind: " + raw);
            };
        }
    }

    public record DiffLine(String op, int beforeLine, int afterLine, String text) {}

    private ArtifactSanitizer() {}

    public static String cleanTitle(String raw) {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("Artifact title required");
        String cleaned = raw.replaceAll("[\\r\\n\\t]+", " ").trim();
        if (cleaned.length() > MAX_TITLE_CHARS) throw new IllegalArgumentException("Artifact title exceeds 120 chars");
        return cleaned;
    }

    public static String validateContent(Kind kind, String content) {
        if (content == null || content.isBlank()) throw new IllegalArgumentException("Artifact content required");
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_CONTENT_BYTES) {
            throw new IllegalArgumentException("Artifact content exceeds 256 KB limit");
        }
        if (kind == Kind.HTML || kind == Kind.SVG) {
            for (Rule rule : FORBIDDEN_HTML_RULES) {
                if (rule.pattern().matcher(content).find()) {
                    throw new IllegalArgumentException("Artifact rejected by sandbox policy [" + rule.code() + "]: " + rule.message());
                }
            }
            if (kind == Kind.SVG && !content.toLowerCase(Locale.ROOT).contains("<svg")) {
                throw new IllegalArgumentException("SVG artifact must contain <svg root element");
            }
        }
        if (kind == Kind.CHART_JSON) {
            String trimmed = content.trim();
            if (!(trimmed.startsWith("{") && trimmed.endsWith("}"))) {
                throw new IllegalArgumentException("CHART_JSON artifact must be a JSON object");
            }
        }
        return content;
    }

    public static String applyPatch(String current, String target, String replacement) {
        if (current == null) throw new IllegalArgumentException("Missing base content");
        if (target == null || target.isEmpty()) throw new IllegalArgumentException("Patch target must not be empty");
        if (replacement == null) throw new IllegalArgumentException("Patch replacement must not be null");
        int first = current.indexOf(target);
        if (first < 0) throw new IllegalArgumentException("Patch target not found in artifact");
        int second = current.indexOf(target, first + target.length());
        if (second >= 0) throw new IllegalArgumentException("Patch target is ambiguous across multiple locations");
        return current.substring(0, first) + replacement + current.substring(first + target.length());
    }

    public static List<DiffLine> computeLineDiff(String before, String after) {
        String[] a = (before == null ? "" : before).split("\\R", -1);
        String[] b = (after == null ? "" : after).split("\\R", -1);
        int n = a.length, m = b.length;
        int[][] lcs = new int[n + 1][m + 1];
        for (int i = n - 1; i >= 0; i--) {
            for (int j = m - 1; j >= 0; j--) {
                if (a[i].equals(b[j])) lcs[i][j] = 1 + lcs[i + 1][j + 1];
                else lcs[i][j] = Math.max(lcs[i + 1][j], lcs[i][j + 1]);
            }
        }
        List<DiffLine> out = new ArrayList<>();
        int i = 0, j = 0;
        while (i < n && j < m) {
            if (a[i].equals(b[j])) {
                out.add(new DiffLine("=", i + 1, j + 1, a[i]));
                i++;
                j++;
            } else if (lcs[i + 1][j] >= lcs[i][j + 1]) {
                out.add(new DiffLine("-", i + 1, j + 1, a[i]));
                i++;
            } else {
                out.add(new DiffLine("+", i + 1, j + 1, b[j]));
                j++;
            }
        }
        while (i < n) out.add(new DiffLine("-", ++i, j + 1, a[i - 1]));
        while (j < m) out.add(new DiffLine("+", i + 1, ++j, b[j - 1]));
        return List.copyOf(out);
    }

    public static String wrapSandboxHtml(Kind kind, String title, String content) {
        String safeTitle = title.replace("<", "&lt;").replace(">", "&gt;");
        String csp = "<meta http-equiv=\"Content-Security-Policy\" "
                + "content=\"default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src data:;\">";
        return switch (kind) {
            case HTML -> "<!doctype html><html><head><meta charset=\"utf-8\">" + csp
                    + "<title>" + safeTitle + "</title></head><body>" + content + "</body></html>";
            case SVG -> "<!doctype html><html><head><meta charset=\"utf-8\">" + csp
                    + "<title>" + safeTitle + "</title>"
                    + "<style>body{margin:0;display:grid;place-items:center;min-height:100vh;background:#f8fafc;}</style>"
                    + "</head><body>" + content + "</body></html>";
            case MARKDOWN, MERMAID, CHART_JSON -> "<!doctype html><html><head><meta charset=\"utf-8\">" + csp
                    + "<title>" + safeTitle + "</title>"
                    + "<style>body{font-family:ui-monospace,Consolas,monospace;margin:20px;background:#0f172a;color:#e2e8f0;white-space:pre-wrap;}</style>"
                    + "</head><body>" + content.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                    + "</body></html>";
        };
    }
}
