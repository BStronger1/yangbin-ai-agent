package com.yangbin.yangbinaiagent.channel;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.security.PromptInjectionGuard;
import com.yangbin.yangbinaiagent.storage.AccountStorageRegistry;
import com.yangbin.yangbinaiagent.storage.WalSegmentedStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/**
 * Enterprise IM channel gateway (Feishu / DingTalk / Telegram) mapping external threads to
 * isolated session keys, enforcing HMAC replay protection & PromptInjectionGuard quarantine.
 */
@Service
public class ChannelGatewayService {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> SUPPORTED = Set.of("feishu", "dingtalk", "telegram");

    public record ChannelThreadMapping(String mappingId, String platform, String threadId, String actorId,
                                       String sessionKey, long updatedAtMs) {}

    public record ChannelInboundEvent(String platform, String threadId, String actorId, String text) {}

    public record ChannelCardReply(String platform, String threadId, String sessionKey,
                                   boolean quarantined, List<String> injectionRules,
                                   String cardMarkdown, String deepLink) {}

    private final ChannelProperties properties;
    private final ChannelSignatureVerifier verifier;
    private final PromptInjectionGuard injectionGuard;
    private final AccountStorageRegistry.Namespace<ChannelThreadMapping> store;

    @Autowired
    public ChannelGatewayService(ChannelProperties properties, ChannelSignatureVerifier verifier,
                                 PromptInjectionGuard injectionGuard, AccountStorageRegistry registry) {
        this.properties = properties;
        this.verifier = verifier;
        this.injectionGuard = injectionGuard;
        this.store = registry.register("channel-threads", new WalSegmentedStore.Codec<>() {
            @Override
            public String encode(String owner, ChannelThreadMapping value) throws IOException {
                return JSON.writeValueAsString(new Envelope(owner, value));
            }

            @Override
            public ChannelThreadMapping decode(String owner, String json) throws IOException {
                var node = JSON.readTree(json);
                if (!owner.equals(node.path("owner").textValue())) throw new IOException("Foreign channel frame");
                return JSON.treeToValue(node.required("value"), ChannelThreadMapping.class);
            }

            @Override
            public String key(ChannelThreadMapping value) { return value.mappingId(); }

            @Override
            public long timestampMs(ChannelThreadMapping value) { return value.updatedAtMs(); }
        }, 512);
    }

    private record Envelope(String owner, ChannelThreadMapping value) {}

    public static final class GatewayDisabledException extends IllegalStateException {
        public GatewayDisabledException(String msg) { super(msg); }
    }

    public static final class UnauthorizedWebhookException extends SecurityException {
        public UnauthorizedWebhookException(String msg) { super(msg); }
    }

    public Map<String, Object> capabilities() {
        return Map.of(
                "enabled", properties.isEnabled(),
                "supportedPlatforms", List.of("feishu", "dingtalk", "telegram"),
                "replayWindowSeconds", properties.getReplayWindowSeconds()
        );
    }

    public ChannelCardReply handleSignedWebhook(String platform, long timestampSec, String nonce,
                                                String signature, String rawBody, ChannelInboundEvent event) {
        if (!properties.isEnabled()) {
            throw new GatewayDisabledException("企业 IM Bot 网关默认关闭 (fail-closed)，需显式开启 app.channels.enabled");
        }
        String normPlatform = platform == null ? "" : platform.trim().toLowerCase(Locale.ROOT);
        if (!SUPPORTED.contains(normPlatform)) {
            throw new IllegalArgumentException("Unsupported channel platform: " + normPlatform);
        }
        String secret = properties.secretForPlatform(normPlatform);
        boolean ok = verifier.verifyAndConsume(
                normPlatform, secret, timestampSec, nonce, signature, rawBody, properties.getReplayWindowSeconds());
        if (!ok) {
            throw new UnauthorizedWebhookException("Webhook 签名无效、超期或存在重放风险");
        }

        String threadId = Objects.requireNonNullElse(event.threadId(), "default-thread").trim();
        String actorId = Objects.requireNonNullElse(event.actorId(), "anonymous").trim();
        String text = Objects.requireNonNullElse(event.text(), "").trim();
        String mappingId = normPlatform + ":" + shortHash(normPlatform + "|" + threadId);
        String sessionKey = "im-" + normPlatform + "-" + shortHash(mappingId + "|" + actorId);

        long now = System.currentTimeMillis();
        store.open("admin").append(new ChannelThreadMapping(mappingId, normPlatform, threadId, actorId, sessionKey, now));

        PromptInjectionGuard.InspectionResult scan = injectionGuard.inspect("user", text);
        boolean quarantined = scan.detected() && (scan.riskLevel() == PromptInjectionGuard.RiskLevel.HIGH
                || scan.riskLevel() == PromptInjectionGuard.RiskLevel.CRITICAL);
        List<String> rules = scan.findings().stream().map(PromptInjectionGuard.Finding::ruleId).toList();

        String cardMarkdown = quarantined
                ? "### [安全隔离] 检测到疑似提示注入\n- 平台：`" + normPlatform + "` · 会话：`" + sessionKey + "`\n- 触发规则：" + String.join(", ", rules) + "\n- 处理结果：已拒绝透传到工作区工具，需人工复核。"
                : "### Yangbin AI Agent 响应卡片\n- 平台：`" + normPlatform + "` · 会话：`" + sessionKey + "`\n- 指令摘要：" + (scan.sanitizedText().isEmpty() ? "(空消息)" : truncate(scan.sanitizedText(), 140)) + "\n- 状态：已安全接入并绑定隔离会话。";

        return new ChannelCardReply(
                normPlatform,
                threadId,
                sessionKey,
                quarantined,
                rules,
                cardMarkdown,
                "/assistant?chatId=" + sessionKey
        );
    }

    public List<ChannelThreadMapping> listMappings() {
        return store.open("admin").records();
    }

    private static String shortHash(String input) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(12);
            for (int i = 0; i < 6; i++) sb.append(String.format("%02x", bytes[i]));
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
