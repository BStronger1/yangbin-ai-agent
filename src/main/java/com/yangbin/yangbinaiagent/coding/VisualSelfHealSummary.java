package com.yangbin.yangbinaiagent.coding;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.yangbin.yangbinaiagent.security.PiiGuardService;
import java.net.URI;
import java.util.*;

/** Bounded measurements only. A later check must cover the same surface to prove healing. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record VisualSelfHealSummary(int beforeChecks, int afterChecks, Check before, Check after,
        int overflowDelta, int consoleErrorDelta, int brokenImageDelta, boolean healed) {
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Viewport(int width, boolean overflow, int overflowPx, int brokenImages, int consoleErrors,
            int height, int occlusionCount) {
        public Viewport(int width, boolean overflow, int overflowPx, int brokenImages, int consoleErrors) {
            this(width, overflow, overflowPx, brokenImages, consoleErrors, 900, 0);
        }
        public Viewport { if (height == 0) height = 900; }
    }
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Issue(String code, String severity, Integer viewport, String message) {}
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Check(String phase, String target, String engine, boolean passed, List<Viewport> viewports,
            int overflowCount, int consoleErrorCount, int brokenImageCount, String mode, int occlusionCount,
            List<Issue> issues, List<String> visualReviewNotes) {
        public Check(String phase, String target, String engine, boolean passed, List<Viewport> viewports,
                int overflowCount, int consoleErrorCount, int brokenImageCount) {
            this(phase, target, engine, passed, viewports, overflowCount, consoleErrorCount, brokenImageCount,
                    staticMode(engine), 0, List.of(), List.of());
        }
        public Check {
            if (mode == null || mode.isBlank()) mode = staticMode(engine);
            viewports = viewports == null ? List.of() : List.copyOf(viewports);
            issues = issues == null ? List.of() : List.copyOf(issues);
            visualReviewNotes = visualReviewNotes == null ? List.of() : List.copyOf(visualReviewNotes);
        }
    }

    public VisualSelfHealSummary add(Check check) {
        boolean prior = "before".equals(check.phase());
        Check b = prior ? check : before, a = prior ? null : check;
        // A new baseline invalidates an older successful after-check, including a different target.
        boolean comparable = b != null && a != null && Objects.equals(b.target(), a.target()) && Objects.equals(b.engine(), a.engine())
                && Objects.equals(b.mode(), a.mode()) && surface(b).equals(surface(a));
        return new VisualSelfHealSummary(beforeChecks + (prior ? 1 : 0), afterChecks + (prior ? 0 : 1), b, a,
                comparable ? a.overflowCount() - b.overflowCount() : 0,
                comparable ? a.consoleErrorCount() - b.consoleErrorCount() : 0,
                comparable ? a.brokenImageCount() - b.brokenImageCount() : 0,
                comparable && !b.passed() && a.passed());
    }
    public static VisualSelfHealSummary empty() { return new VisualSelfHealSummary(0, 0, null, null, 0, 0, 0, false); }
    public static Check sanitize(Map<String,Object> raw) {
        String phase = Objects.toString(raw.get("phase"), "");
        String engine = Objects.toString(raw.get("engine"), "");
        String target = Objects.toString(raw.get("target"), "");
        String mode = Objects.toString(raw.get("mode"), staticMode(engine));
        boolean dynamic = mode.startsWith("dynamic_loopback_");
        if (!Set.of("before", "after").contains(phase) || !Set.of("static_dom_audit", "browser_dom_audit").contains(engine)
                || !Set.of(staticMode(engine), "browser_dom_audit".equals(engine) ? "dynamic_loopback_browser" : "dynamic_loopback_static_fallback").contains(mode)
                || target.length() > 4096 || target.chars().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("Invalid visual check");
        if (dynamic) {
            validatePreviewTarget(target);
            if (raw.containsKey("previewUrl") && !target.equals(raw.get("previewUrl")))
                throw new IllegalArgumentException("Invalid visual preview target");
        } else if (!target.toLowerCase(Locale.ROOT).matches(".*\\.html?") || target.startsWith("/")
                || target.indexOf(':') >= 0 || target.indexOf('\\') >= 0 || target.chars().anyMatch(Character::isISOControl)
                || Arrays.stream(target.split("/", -1)).filter(p -> !p.isEmpty() && !p.equals(".")).anyMatch(VisualSelfHealSummary::unsafePart))
            throw new IllegalArgumentException("Invalid visual check");
        if (!(raw.get("viewports") instanceof List<?> values) || values.isEmpty() || values.size() > 8)
            throw new IllegalArgumentException("Invalid visual check viewports");
        var viewports = new ArrayList<Viewport>();
        var widths = new HashSet<Integer>();
        for (Object value : values) {
            if (!(value instanceof Map<?,?> vp)) throw new IllegalArgumentException("Invalid visual check viewport");
            int width = count(vp.get("width"));
            if (width < 240 || width > 4096 || !widths.add(width)) throw new IllegalArgumentException("Invalid visual check width");
            int overflowPx = count(vp.get("overflowPx"));
            int height = vp.containsKey("height") ? count(vp.get("height")) : dynamic && width == 390 ? 844 : 900;
            if (height < 240 || height > 4096) throw new IllegalArgumentException("Invalid visual check height");
            viewports.add(new Viewport(width, Boolean.TRUE.equals(vp.get("overflow")) || overflowPx > 0,
                    overflowPx, count(vp.get("brokenImages")), count(vp.get("consoleErrors")), height,
                    vp.containsKey("occlusionCount") ? count(vp.get("occlusionCount")) : 0));
        }
        int overflow = (int) viewports.stream().filter(Viewport::overflow).count();
        int console = viewports.stream().mapToInt(Viewport::consoleErrors).sum(), broken = viewports.stream().mapToInt(Viewport::brokenImages).sum();
        // Keep global static findings if present; never hide nonzero per-viewport measurements.
        overflow = Math.max(overflow, count(raw.get("overflowCount")));
        console = Math.max(console, count(raw.get("consoleErrorCount")));
        broken = Math.max(broken, count(raw.get("brokenImageCount")));
        int occlusion = Math.max(viewports.stream().mapToInt(Viewport::occlusionCount).sum(),
                raw.containsKey("occlusionCount") ? count(raw.get("occlusionCount")) : 0);
        List<Issue> issues = sanitizeIssues(raw.get("issues"));
        List<String> notes = sanitizeNotes(raw.get("visualReviewNotes"));
        // A runtime cannot claim success while reporting contradictory nonzero measurements.
        boolean passed = Boolean.TRUE.equals(raw.get("passed")) && overflow == 0 && console == 0 && broken == 0 && occlusion == 0
                && issues.stream().noneMatch(item -> "error".equals(item.severity()));
        return new Check(phase, target, engine, passed, List.copyOf(viewports), overflow, console, broken, mode, occlusion, issues, notes);
    }
    private static String staticMode(String engine) { return "browser_dom_audit".equals(engine) ? "static_file_browser" : "static_file_fallback"; }
    private static List<String> surface(Check check) {
        return check.viewports().stream().map(v -> v.width() + "x" + v.height()).sorted().toList();
    }
    private static void validatePreviewTarget(String target) {
        try {
            URI uri = URI.create(target);
            if (!"http".equals(uri.getScheme()) || !Set.of("127.0.0.1", "localhost").contains(uri.getHost())
                    || uri.getPort() < 1024 || uri.getPort() > 65535 || uri.getRawUserInfo() != null || uri.getRawFragment() != null)
                throw new IllegalArgumentException();
        } catch (RuntimeException invalid) { throw new IllegalArgumentException("Invalid loopback visual preview target"); }
    }
    private static List<Issue> sanitizeIssues(Object value) {
        if (value == null) return List.of();
        if (!(value instanceof List<?> entries) || entries.size() > 200) throw new IllegalArgumentException("Invalid visual issues");
        var messages = Map.ofEntries(
                Map.entry("HORIZONTAL_OVERFLOW", "页面存在横向溢出"), Map.entry("BROKEN_IMAGE", "页面存在断图"),
                Map.entry("CONSOLE_ERROR", "页面产生控制台或运行错误"), Map.entry("SCRIPT_SYNTAX_ERROR", "静态脚本语法检查失败"),
                Map.entry("ELEMENT_OCCLUDED", "按钮或输入框被固定/粘性元素遮挡"), Map.entry("ELEMENT_INVISIBLE", "按钮或输入框不可见"),
                Map.entry("MISSING_VIEWPORT", "页面缺少移动端视口声明"), Map.entry("BROWSER_UNAVAILABLE", "浏览器不可用，仅完成静态检查"),
                Map.entry("STATIC_MODULE_UNCHECKED", "静态检查未执行模块脚本"));
        var issues = new ArrayList<Issue>();
        for (Object entry : entries) {
            if (!(entry instanceof Map<?,?> item)) throw new IllegalArgumentException("Invalid visual issue");
            String code = Objects.toString(item.get("code"), "");
            String severity = Objects.toString(item.get("severity"), "error");
            if (!Set.of("warning", "error").contains(severity)) throw new IllegalArgumentException("Invalid visual issue severity");
            Integer viewport = item.get("viewport") == null ? null : count(item.get("viewport"));
            // Console, HTML text, selectors and arbitrary tool fields are intentionally omitted.
            issues.add(new Issue(messages.containsKey(code) ? code : "VISUAL_CHECK_FINDING", severity, viewport,
                    messages.getOrDefault(code, "视觉检查提示；详情见受控工具回执")));
        }
        return List.copyOf(issues);
    }
    private static List<String> sanitizeNotes(Object value) {
        if (value == null) return List.of();
        if (!(value instanceof List<?> entries) || entries.size() > 20) throw new IllegalArgumentException("Invalid visual review notes");
        var guard = new PiiGuardService(); guard.setMode("redact");
        var notes = new ArrayList<String>();
        for (Object entry : entries) {
            if (!(entry instanceof String text) || text.length() > 2000) throw new IllegalArgumentException("Invalid visual review note");
            String safe = guard.scan(text).sanitizedText().replaceAll("[\\p{Cntrl}&&[^\\n\\t]]", "").strip();
            if (!safe.isBlank()) notes.add(safe);
        }
        return List.copyOf(notes);
    }
    private static boolean unsafePart(String part) {
        return part.equals("..") || part.endsWith(".") || part.endsWith(" ")
                || part.matches("(?i)(?:con|prn|aux|nul|com[0-9]|lpt[0-9])(?:\\..*)?")
                || part.matches("(?i)(?:\\.git|\\.ssh|\\.aws|\\.codex|\\.pi|node_modules)")
                || part.matches("(?i)(?:\\.env|credentials|auth|secrets)(?:\\..*)?")
                || part.toLowerCase(Locale.ROOT).startsWith(".coding-write-") || part.matches("(?i).*\\.(?:pem|key|p12|pfx)");
    }
    private static int count(Object value) {
        if (!(value instanceof Number n) || !Double.isFinite(n.doubleValue()) || n.doubleValue() != n.intValue() || n.intValue() < 0 || n.intValue() > 1_000_000)
            throw new IllegalArgumentException("Invalid visual check count");
        return n.intValue();
    }
}
