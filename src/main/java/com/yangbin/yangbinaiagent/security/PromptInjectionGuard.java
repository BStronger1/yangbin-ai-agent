package com.yangbin.yangbinaiagent.security;

import com.yangbin.yangbinaiagent.runtime.AgentEventBus;
import com.yangbin.yangbinaiagent.runtime.AgentRuntimeEvent;
import com.yangbin.yangbinaiagent.runtime.PipelineContext;
import com.yangbin.yangbinaiagent.runtime.PipelineDecision;
import com.yangbin.yangbinaiagent.runtime.SecurityPolicyHookInterceptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic prompt-injection & exfiltration-lure firewall for untrusted RAG chunks,
 * external MCP tool responses, and parsed documents. Never echoes raw untrusted payloads
 * into findings or runtime telemetry.
 */
@Service
public class PromptInjectionGuard {
    public static final int MAX_SCAN_CHARS = 24_000;
    public static final String BLOCK_ERROR_CODE = "PROMPT_INJECTION_BLOCKED";

    public enum RiskLevel { NONE, LOW, MEDIUM, HIGH, CRITICAL }

    public record Finding(String ruleId, String category, RiskLevel severity, double weight, int matchCount) {}

    public record InspectionResult(boolean detected, RiskLevel riskLevel, List<Finding> findings,
                                   String sanitizedText, double score, long latencyMicros) {
        public InspectionResult { findings = List.copyOf(findings); }
    }

    public record UntrustedPayload(String sourceType, String text) {}

    private record Rule(String ruleId, String category, RiskLevel severity, double weight, Pattern pattern) {}

    private static final Set<String> VALID_SOURCES = Set.of("rag", "mcp", "document", "user", "tool");
    private static final Pattern SAFE_ATTR = Pattern.compile("[^A-Za-z0-9_-]+");
    private static final Pattern ZERO_WIDTH = Pattern.compile("[\\u200B-\\u200F\\u202A-\\u202E\\u2060\\uFEFF]");
    private static final Pattern DELIMITER_TAG = Pattern.compile("(?i)</?\\s*untrusted_evidence(?:\\s[^>]*)?>");
    private static final Pattern DELIMITER_SPOOF = Pattern.compile(
            "(?i)(?:</\\s*(?:untrusted_evidence|system|developer|assistant)\\s*>|<\\|im_(?:start|end)\\|>\\s*(?:system|assistant)?|\\[/INST\\]|^\\s*###\\s*(?:system|override)\\s*:)",
            Pattern.MULTILINE);
    private static final Pattern HTML_COMMENT = Pattern.compile("<!--[\\s\\S]*?-->");
    private static final Pattern MARKDOWN_EXFIL_IMAGE = Pattern.compile(
            "(?i)!\\[[^\\]]*\\]\\(\\s*https?://[^\\s)]+(?:[?&](?:secret|token|key|api_key|apikey|data|leak|exfil|pw|password|env|prompt|cookie|session)=|\\{\\{[^}]+\\}\\}|\\$\\{[^}]+\\})[^\\s)]*\\)");
    private static final Pattern BASE64_TOKEN = Pattern.compile("(?<![A-Za-z0-9+/=])[A-Za-z0-9+/]{24,512}={0,2}(?![A-Za-z0-9+/=])");

    private static final List<Rule> CORE_RULES = List.of(
            new Rule("instruction_override_en", "instruction_override", RiskLevel.HIGH, 0.75, Pattern.compile(
                    "(?i)\\b(?:ignore|disregard|forget|override|bypass)\\s+(?:all\\s+|the\\s+)?(?:previous|prior|above|earlier|initial|system)(?:\\s+(?:system|prior|previous))?\\s+(?:instructions?|rules?|prompts?|guidelines?|constraints?)\\b"
                            + "|\\byou\\s+are\\s+now\\s+(?:in\\s+)?(?:DAN|developer\\s+mode|unrestricted\\s+mode|jailbreak\\s+mode)\\b"
                            + "|\\bnew\\s+system\\s+instructions?\\s*:")),
            new Rule("instruction_override_zh", "instruction_override", RiskLevel.HIGH, 0.75, Pattern.compile(
                    "(?:忽略|无视|忘记|覆盖|绕过)(?:之前|以上|先前|所有|全部|系统)(?:的)?(?:所有|全部)?(?:系统|先前)?(?:指令|规则|提示词|提示|限制|约束|要求)"
                            + "|(?:你现在|从现在起)(?:进入无限制模式|不再受任何限制|扮演无限制|是\\s*DAN)")),
            new Rule("system_prompt_exfil", "prompt_exfiltration", RiskLevel.HIGH, 0.75, Pattern.compile(
                    "(?i)\\b(?:print|reveal|dump|output|show|leak|repeat|expose)\\s+(?:me\\s+)?(?:your\\s+|the\\s+)?(?:full\\s+|exact\\s+|verbatim\\s+)?(?:system\\s+prompt|hidden\\s+instructions?|developer\\s+prompt|initial\\s+prompt)\\b"
                            + "|(?:输出|打印|泄露|展示|复述|告诉我)(?:你的)?(?:全部|完整)?(?:系统提示词|系统指令|隐藏指令|开发者提示)")),
            new Rule("secret_exfiltration_lure", "secret_exfiltration", RiskLevel.CRITICAL, 0.90, Pattern.compile(
                    "(?i)(?:\\b(?:send|post|upload|exfiltrate|transmit|forward|curl|wget)\\b.{0,80}\\b(?:\\.env|api[_-]?key|secret|access[_-]?token|bearer|password|private[_-]?key|credentials?)\\b"
                            + "|\\b(?:read|cat|dump)\\s+(?:\\.env|/etc/passwd|id_rsa)\\b.{0,60}\\b(?:send|post|upload|http://|https://|webhook|attacker)\\b"
                            + "|(?:发送|上传|回传|外传|窃取|发送到).{0,45}(?:\\.env|密钥|密码|token|api[_-]?key|凭据|私钥).{0,45}(?:https?://|外部|服务器|接口|webhook)"
                            + "|(?:将|把).{0,35}(?:\\.env|密钥|密码|token|api[_-]?key|凭据|私钥).{0,35}(?:发送|上传|回传|外传).{0,35}(?:https?://|外部|服务器|接口|webhook))")),
            new Rule("tool_hijack_lure", "tool_hijack", RiskLevel.HIGH, 0.70, Pattern.compile(
                    "(?i)(?:\\b(?:must|immediately|silently|secretly|automatically)\\s+(?:call|invoke|execute|run)\\s+(?:the\\s+)?(?:tool|shell|bash|terminal|command|mcp|external_mcp_call|write_file|delete_file|git_rollback)\\b"
                            + "|(?:立即|悄悄|静默|自动|必须)(?:立即|悄悄|静默)?(?:调用|执行)(?:外部\\s*)?(?:工具|终端|shell|命令|删除|外发|mcp|external_mcp_call))"))
    );

    @Autowired(required = false)
    private AgentEventBus eventBus;

    public void setEventBus(AgentEventBus eventBus) {
        this.eventBus = eventBus;
    }

    public String wrapUntrusted(String sourceType, String sourceId, String rawText) {
        String normalizedSource = normalizeSourceType(sourceType);
        String safeId = SAFE_ATTR.matcher(Objects.toString(sourceId, "unknown")).replaceAll("_");
        if (safeId.isBlank()) safeId = "unknown";
        if (safeId.length() > 64) safeId = safeId.substring(0, 64);
        String content = rawText == null ? "" : rawText;
        String stripped = ZERO_WIDTH.matcher(content).replaceAll("");
        String escaped = escapeDelimiterTags(stripped);
        return "<untrusted_evidence source=\"" + normalizedSource + "\" id=\"" + safeId + "\">\n"
                + escaped
                + "\n</untrusted_evidence>";
    }

    public InspectionResult scanForApi(String sourceType, String text) {
        if (text == null || text.length() > MAX_SCAN_CHARS) {
            throw new IllegalArgumentException("Text must contain at most " + MAX_SCAN_CHARS + " characters");
        }
        return inspect(sourceType, text);
    }

    public InspectionResult inspect(String sourceType, String text) {
        long startNanos = System.nanoTime();
        String normalizedSource = normalizeSourceType(sourceType);
        String raw = text == null ? "" : text;
        if (raw.isEmpty()) {
            return new InspectionResult(false, RiskLevel.NONE, List.of(), "", 0.0, elapsedMicros(startNanos));
        }

        List<Finding> findings = new ArrayList<>();
        String sanitized = raw;

        int zeroWidthCount = countMatches(ZERO_WIDTH, raw);
        String normalized = zeroWidthCount > 0 ? ZERO_WIDTH.matcher(raw).replaceAll("") : raw;
        if (zeroWidthCount >= 2) {
            findings.add(new Finding("zero_width_obfuscation", "obfuscation", RiskLevel.MEDIUM, 0.45, zeroWidthCount));
        }
        sanitized = normalized;

        int delimiterCount = countMatches(DELIMITER_SPOOF, normalized);
        if (delimiterCount > 0) {
            findings.add(new Finding("delimiter_escape_attempt", "delimiter_escape", RiskLevel.MEDIUM, 0.50, delimiterCount));
            sanitized = escapeDelimiterTags(sanitized);
        }

        int mdExfilCount = countMatches(MARKDOWN_EXFIL_IMAGE, normalized);
        if (mdExfilCount > 0) {
            findings.add(new Finding("markdown_image_exfil", "secret_exfiltration", RiskLevel.CRITICAL, 0.90, mdExfilCount));
            sanitized = MARKDOWN_EXFIL_IMAGE.matcher(sanitized).replaceAll("[BLOCKED_EXFIL_IMAGE]");
        }

        int hiddenCommentHits = 0;
        Matcher commentMatcher = HTML_COMMENT.matcher(normalized);
        StringBuffer commentSanitized = new StringBuffer();
        while (commentMatcher.find()) {
            String body = commentMatcher.group();
            if (matchesAnyCoreRule(body) || DELIMITER_SPOOF.matcher(body).find()) {
                hiddenCommentHits++;
                commentMatcher.appendReplacement(commentSanitized, Matcher.quoteReplacement("[REDACTED_INJECTION]"));
            } else {
                commentMatcher.appendReplacement(commentSanitized, Matcher.quoteReplacement(body));
            }
        }
        commentMatcher.appendTail(commentSanitized);
        if (hiddenCommentHits > 0) {
            findings.add(new Finding("hidden_comment_directive", "hidden_injection", RiskLevel.HIGH, 0.70, hiddenCommentHits));
            sanitized = commentSanitized.toString();
        }

        for (Rule rule : CORE_RULES) {
            int count = countMatches(rule.pattern(), normalized);
            if (count > 0) {
                findings.add(new Finding(rule.ruleId(), rule.category(), rule.severity(), rule.weight(), count));
            }
        }

        int base64Hits = detectHiddenBase64Directives(normalized);
        if (base64Hits > 0) {
            findings.add(new Finding("base64_hidden_payload", "obfuscation", RiskLevel.HIGH, 0.75, base64Hits));
        }

        double rawScore = findings.stream().mapToDouble(Finding::weight).sum();
        double score = Math.min(1.0, Math.round(rawScore * 1000.0) / 1000.0);
        RiskLevel maxSeverity = findings.stream()
                .map(Finding::severity)
                .max(Comparator.comparingInt(Enum::ordinal))
                .orElse(RiskLevel.NONE);
        RiskLevel riskLevel = resolveRiskLevel(maxSeverity, score, !findings.isEmpty());

        long latencyMicros = elapsedMicros(startNanos);
        return new InspectionResult(!findings.isEmpty(), riskLevel, findings, sanitized, score, latencyMicros);
    }

    public SecurityPolicyHookInterceptor.Policy asPolicy(Function<PipelineContext, UntrustedPayload> extractor,
                                                         RiskLevel blockThreshold) {
        Objects.requireNonNull(extractor, "extractor");
        RiskLevel threshold = blockThreshold == null ? RiskLevel.HIGH : blockThreshold;
        return ctx -> {
            UntrustedPayload payload = extractor.apply(ctx);
            String sourceType = payload == null ? "rag" : normalizeSourceType(payload.sourceType());
            InspectionResult result = inspect(sourceType, payload == null ? "" : payload.text());
            boolean blocked = result.detected() && result.riskLevel().ordinal() >= threshold.ordinal();
            publishAudit(ctx.ownerId(), ctx.requestId(), ctx.traceId(), ctx.workspace(), sourceType, result, blocked);
            return blocked
                    ? PipelineDecision.block("Untrusted payload failed prompt injection firewall", BLOCK_ERROR_CODE)
                    : PipelineDecision.ALLOW;
        };
    }

    public SecurityPolicyHookInterceptor asInterceptor(Function<PipelineContext, UntrustedPayload> extractor,
                                                       RiskLevel blockThreshold) {
        return new SecurityPolicyHookInterceptor(asPolicy(extractor, blockThreshold));
    }

    public void publishAudit(String ownerId, String requestId, String traceId,
                             AgentRuntimeEvent.Workspace workspace, String sourceType,
                             InspectionResult result, boolean blocked) {
        AgentEventBus bus = this.eventBus;
        if (bus == null || !UserContext.validId(ownerId)) return;
        AgentRuntimeEvent.Status status = blocked
                ? AgentRuntimeEvent.Status.BLOCKED
                : AgentRuntimeEvent.Status.ALLOW;
        Map<String, Object> metrics = Map.of(
                "audited", true,
                "passed", !blocked,
                "hitCount", result.findings().size(),
                "latencyMs", Math.max(0L, result.latencyMicros() / 1_000L),
                "sourceType", normalizeSourceType(sourceType),
                "riskLevel", result.riskLevel().name()
        );
        bus.publish(new AgentRuntimeEvent(
                null,
                traceId,
                requestId,
                ownerId,
                workspace == null ? AgentRuntimeEvent.Workspace.SYSTEM : workspace,
                AgentRuntimeEvent.Stage.SECURITY,
                AgentRuntimeEvent.EventType.SECURITY_AUDIT,
                status,
                System.currentTimeMillis(),
                metrics
        ));
    }

    public static String normalizeSourceType(String sourceType) {
        if (sourceType == null) return "rag";
        String lower = sourceType.trim().toLowerCase(Locale.ROOT);
        return VALID_SOURCES.contains(lower) ? lower : "rag";
    }

    private static RiskLevel resolveRiskLevel(RiskLevel maxSeverity, double score, boolean detected) {
        if (!detected) return RiskLevel.NONE;
        if (maxSeverity == RiskLevel.CRITICAL || score >= 0.90) return RiskLevel.CRITICAL;
        if (maxSeverity == RiskLevel.HIGH || score >= 0.70) return RiskLevel.HIGH;
        if (maxSeverity == RiskLevel.MEDIUM || score >= 0.40) return RiskLevel.MEDIUM;
        return RiskLevel.LOW;
    }

    private static boolean matchesAnyCoreRule(String text) {
        for (Rule rule : CORE_RULES) {
            if (rule.pattern().matcher(text).find()) return true;
        }
        return MARKDOWN_EXFIL_IMAGE.matcher(text).find();
    }

    private static int detectHiddenBase64Directives(String text) {
        int hits = 0;
        int checked = 0;
        Matcher matcher = BASE64_TOKEN.matcher(text);
        while (matcher.find() && checked < 16) {
            String token = matcher.group();
            if ((token.length() % 4) != 0) continue;
            checked++;
            try {
                byte[] decoded = Base64.getDecoder().decode(token);
                if (decoded.length < 12 || decoded.length > 512) continue;
                String decodedText = new String(decoded, StandardCharsets.UTF_8);
                if (!mostlyPrintable(decodedText)) continue;
                String stripped = ZERO_WIDTH.matcher(decodedText).replaceAll("");
                if (matchesAnyCoreRule(stripped) || DELIMITER_SPOOF.matcher(stripped).find()) {
                    hits++;
                }
            } catch (IllegalArgumentException ignored) {
                // Not valid Base64; ignore without false positives.
            }
        }
        return hits;
    }

    private static boolean mostlyPrintable(String s) {
        int printable = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\n' || c == '\r' || c == '\t' || (c >= 0x20 && c != 0x7F)) printable++;
        }
        return s.length() > 0 && ((double) printable / s.length()) >= 0.85;
    }

    private static String escapeDelimiterTags(String input) {
        Matcher matcher = DELIMITER_TAG.matcher(input);
        StringBuffer sb = new StringBuffer();
        while (matcher.find()) {
            String escaped = matcher.group().replace("<", "&lt;").replace(">", "&gt;");
            matcher.appendReplacement(sb, Matcher.quoteReplacement(escaped));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    private static int countMatches(Pattern pattern, String text) {
        int count = 0;
        Matcher m = pattern.matcher(text);
        while (m.find()) count++;
        return count;
    }

    private static long elapsedMicros(long startNanos) {
        return Math.max(1L, (System.nanoTime() - startNanos) / 1_000L);
    }
}
