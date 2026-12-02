package com.yangbin.yangbinaiagent.coding;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.*;

/** Bounded measurements only. A later check must cover the same surface to prove healing. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record VisualSelfHealSummary(int beforeChecks, int afterChecks, Check before, Check after,
        int overflowDelta, int consoleErrorDelta, int brokenImageDelta, boolean healed) {
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Viewport(int width, boolean overflow, int overflowPx, int brokenImages, int consoleErrors) {}
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Check(String phase, String target, String engine, boolean passed, List<Viewport> viewports,
            int overflowCount, int consoleErrorCount, int brokenImageCount) {}

    public VisualSelfHealSummary add(Check check) {
        boolean prior = "before".equals(check.phase());
        Check b = prior ? check : before, a = prior ? null : check;
        // A new baseline invalidates an older successful after-check, including a different target.
        boolean comparable = b != null && a != null && b.target().equals(a.target()) && b.engine().equals(a.engine())
                && b.viewports().stream().map(Viewport::width).sorted().toList().equals(a.viewports().stream().map(Viewport::width).sorted().toList());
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
        if (!Set.of("before", "after").contains(phase) || !Set.of("static_dom_audit", "browser_dom_audit").contains(engine)
                || target.length() > 4096 || !target.toLowerCase(Locale.ROOT).matches(".*\\.html?") || target.startsWith("/")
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
            viewports.add(new Viewport(width, Boolean.TRUE.equals(vp.get("overflow")) || overflowPx > 0,
                    overflowPx, count(vp.get("brokenImages")), count(vp.get("consoleErrors"))));
        }
        int overflow = (int) viewports.stream().filter(Viewport::overflow).count();
        int console = viewports.stream().mapToInt(Viewport::consoleErrors).sum(), broken = viewports.stream().mapToInt(Viewport::brokenImages).sum();
        // Keep global static findings if present; never hide nonzero per-viewport measurements.
        overflow = Math.max(overflow, count(raw.get("overflowCount")));
        console = Math.max(console, count(raw.get("consoleErrorCount")));
        broken = Math.max(broken, count(raw.get("brokenImageCount")));
        // A runtime cannot claim success while reporting contradictory nonzero measurements.
        boolean passed = Boolean.TRUE.equals(raw.get("passed")) && overflow == 0 && console == 0 && broken == 0
                && viewports.stream().noneMatch(v -> v.overflow() || v.brokenImages() > 0 || v.consoleErrors() > 0);
        return new Check(phase, target, engine, passed, List.copyOf(viewports), overflow, console, broken);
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
