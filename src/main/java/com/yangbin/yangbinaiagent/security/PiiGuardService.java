package com.yangbin.yangbinaiagent.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import java.util.*;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/** Deterministic, in-memory pre-send inspection. Never logs or persists supplied text. */
@Service
public class PiiGuardService {
    @Value("${app.security.pii-guard.mode:audit}") private volatile String mode = "audit";
    @Value("${app.security.pii-guard.outbound-enabled:false}") private volatile boolean outboundEnabled;
    public static final String BLOCKED_MESSAGE = "安全保护已阻止发送：消息包含密钥或个人敏感信息，请移除敏感内容后重试。本次未调用上游模型。";
    public record Finding(String category, int count, String maskedSample) {}
    public record Summary(String action, List<String> categories, int redactedCount) {
        public Summary { categories = List.copyOf(categories); }
    }
    public record OutboundResult(String action, String sanitizedText, List<Finding> findings, int redactedCount) {
        public OutboundResult { findings = List.copyOf(findings); }
        public Summary summary() { return new Summary(action, findings.stream().map(Finding::category).distinct().toList(), redactedCount); }
    }
    /** Contains only a sanitized result; exception messages never contain submitted text. */
    public static final class BlockedException extends RuntimeException {
        private final OutboundResult result;
        public BlockedException(OutboundResult result) { super(BLOCKED_MESSAGE); this.result = result; }
        public OutboundResult result() { return result; }
    }
    public record ScanResult(String mode, boolean detected, boolean hasSecrets, boolean hasPii,
                             String sanitizedText, List<Finding> findings) {}
    private record Rule(String category, boolean secret, Pattern pattern, Predicate<String> valid) {}
    private record Match(int start, int end) {}
    private static Rule rule(String category, boolean secret, String regex) {
        return new Rule(category, secret, Pattern.compile(regex), value -> true);
    }
    private static final List<Rule> RULES = List.of(
            rule("private_key", true, "-----BEGIN (?:[A-Z0-9]+ )*PRIVATE KEY-----[\\s\\S]*?(?:-----END (?:[A-Z0-9]+ )*PRIVATE KEY-----|$)"),
            rule("api_key", true, "(?<![A-Za-z0-9_])(?:sk-[A-Za-z0-9_-]{8,}|ghp_[A-Za-z0-9]{8,}|AKIA[A-Z0-9]{16}|AIza[A-Za-z0-9_-]{35})(?![A-Za-z0-9_])"),
            rule("bearer_token", true, "(?i)\\bBearer[ \\t]+[A-Za-z0-9._~+/=-]+"),
            rule("jwt", true, "(?<![A-Za-z0-9_-])eyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+(?![A-Za-z0-9_-])"),
            rule("china_mobile", false, "(?<![0-9])1[3-9][0-9]{9}(?![0-9])"),
            new Rule("china_resident_id", false, Pattern.compile("(?<![0-9])[1-9][0-9]{16}[0-9Xx](?![0-9])"), PiiGuardService::validResidentId),
            new Rule("payment_card", false, Pattern.compile("(?<![0-9])[0-9]{16,19}(?![0-9])"), PiiGuardService::validCard),
            rule("email", false, "(?i)(?<![A-Z0-9.!#$%&'*+/=?^_`{|}~-])[A-Z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Z0-9](?:[A-Z0-9-]*[A-Z0-9])?(?:\\.[A-Z0-9](?:[A-Z0-9-]*[A-Z0-9])?)+"));
    public void setMode(String mode) {
        validateMode(mode); this.mode = mode;
    }
    public void setOutboundEnabled(boolean enabled) { outboundEnabled = enabled; }
    public boolean isOutboundEnabled() { return outboundEnabled; }
    /** Checks the entire outbound text in memory, including large assembled history; never truncates it. */
    public OutboundResult inspectOutbound(String text) {
        Objects.requireNonNull(text, "text");
        String currentMode = mode;
        if (!outboundEnabled || "off".equals(currentMode)) return new OutboundResult("pass", text, List.of(), 0);
        var scan = inspect(text, currentMode);
        String action = !scan.detected() ? "pass" : switch (currentMode) {
            case "redact" -> "redacted"; case "block" -> "blocked"; default -> "audit_flagged";
        };
        int count = "redacted".equals(action) ? mergedMatchCount(text) : 0;
        var result = new OutboundResult(action, scan.sanitizedText(), scan.findings(), count);
        if ("blocked".equals(action)) throw new BlockedException(result);
        return result;
    }
    public static Summary merge(Summary first, Summary second) {
        if (first == null) return second; if (second == null) return first;
        var categories = new LinkedHashSet<>(first.categories()); categories.addAll(second.categories());
        var priority = List.of("pass", "audit_flagged", "redacted", "blocked");
        String action = priority.indexOf(first.action()) >= priority.indexOf(second.action()) ? first.action() : second.action();
        return new Summary(action, List.copyOf(categories), first.redactedCount() + second.redactedCount());
    }
    private static void validateMode(String value) {
        if (!Set.of("off", "audit", "redact", "block").contains(Objects.toString(value, ""))) throw new IllegalArgumentException("Invalid PII guard mode");
    }
    public ScanResult scan(String text) {
        String currentMode = mode; validateMode(currentMode);
        if (text == null || text.length() > 24_000) throw new IllegalArgumentException("Text must contain at most 24000 characters");
        return inspect(text, currentMode);
    }
    private ScanResult inspect(String text, String currentMode) {
        validateMode(currentMode);
        if (currentMode.equals("off")) return new ScanResult(currentMode, false, false, false, text, List.of());
        var findings = new ArrayList<Finding>(); var matches = new ArrayList<Match>(); boolean secrets = false, pii = false;
        for (var rule : RULES) {
            var matcher = rule.pattern().matcher(text); int count = 0;
            while (matcher.find()) if (rule.valid().test(matcher.group())) { matches.add(new Match(matcher.start(), matcher.end())); count++; }
            if (count > 0) {
                findings.add(new Finding(rule.category(), count, "[REDACTED]"));
                if (rule.secret()) secrets = true; else pii = true;
            }
        }
        String sanitized = text;
        if ((currentMode.equals("redact") || currentMode.equals("block")) && !matches.isEmpty()) {
            matches.sort(Comparator.comparingInt(Match::start)); var result = new StringBuilder(); int cursor = 0;
            int start = matches.getFirst().start(), end = matches.getFirst().end();
            for (int i = 1; i < matches.size(); i++) {
                var next = matches.get(i);
                if (next.start() <= end) end = Math.max(end, next.end());
                else { result.append(text, cursor, start).append("[REDACTED]"); cursor = end; start = next.start(); end = next.end(); }
            }
            sanitized = result.append(text, cursor, start).append("[REDACTED]").append(text, end, text.length()).toString();
        }
        return new ScanResult(currentMode, !findings.isEmpty(), secrets, pii, sanitized, List.copyOf(findings));
    }
    private static int mergedMatchCount(String text) {
        var matches = new ArrayList<Match>();
        for (var rule : RULES) { var matcher = rule.pattern().matcher(text); while (matcher.find()) if (rule.valid().test(matcher.group())) matches.add(new Match(matcher.start(), matcher.end())); }
        matches.sort(Comparator.comparingInt(Match::start)); int count = 0, end = -1;
        for (var match : matches) { if (match.start() > end) count++; end = Math.max(end, match.end()); }
        return count;
    }
    private static boolean validResidentId(String value) {
        try {
            java.time.LocalDate.parse(value.substring(6, 14), java.time.format.DateTimeFormatter.BASIC_ISO_DATE);
        } catch (java.time.DateTimeException invalid) { return false; }
        int[] weights = {7,9,10,5,8,4,2,1,6,3,7,9,10,5,8,4,2}; int sum = 0;
        for (int i = 0; i < 17; i++) sum += (value.charAt(i) - '0') * weights[i];
        return "10X98765432".charAt(sum % 11) == Character.toUpperCase(value.charAt(17));
    }
    private static boolean validCard(String value) {
        if (value.chars().allMatch(c -> c == value.charAt(0))) return false;
        int sum = 0; boolean twice = false;
        for (int i = value.length() - 1; i >= 0; i--) { int n = value.charAt(i) - '0'; if (twice) { n *= 2; if (n > 9) n -= 9; } sum += n; twice = !twice; }
        return sum % 10 == 0;
    }
}
