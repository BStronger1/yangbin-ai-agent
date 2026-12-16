package com.yangbin.yangbinaiagent.voice;

import com.yangbin.yangbinaiagent.models.ModelEndpointPolicy;
import com.yangbin.yangbinaiagent.security.PiiGuardService;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.util.List;
import java.util.Map;

/** Fail-closed voice STT/TTS service enforcing PII outbound scrubbing and host allowlist. */
@Service
public class VoiceService {
    private final VoiceProperties props;
    private final PiiGuardService piiGuard;

    public VoiceService(VoiceProperties props, PiiGuardService piiGuard) {
        this.props = props;
        this.piiGuard = piiGuard;
    }

    public Map<String, Object> capabilities() {
        return Map.of(
                "enabled", props.isEnabled(),
                "webSpeechSupportedHint", true,
                "maxChars", props.getMaxChars(),
                "allowedHostCount", props.getAllowedHosts().size(),
                "modes", List.of("browser_web_speech", "timestamp_rag_ingest")
        );
    }

    public Map<String, Object> prepareSpeech(String text, String endpoint, String mode) {
        String owner = UserContext.current().id();
        if (!props.isEnabled()) {
            throw new IllegalStateException("语音网关默认关闭 (app.voice.enabled=false)，请使用浏览器本地语音或由管理员显式开启");
        }
        if (text == null || text.isBlank() || text.length() > props.getMaxChars()) {
            throw new IllegalArgumentException("语音文本需为 1–" + props.getMaxChars() + " 字符");
        }
        validateEndpoint(endpoint);
        String piiMode = (mode == null || mode.isBlank()) ? "redact" : mode.trim();
        PiiGuardService localGuard = new PiiGuardService();
        localGuard.setMode(piiMode);
        localGuard.setOutboundEnabled(true);
        PiiGuardService.OutboundResult guardResult;
        try {
            guardResult = localGuard.inspectOutbound(text);
        } catch (PiiGuardService.BlockedException blocked) {
            throw new IllegalArgumentException("语音外发被安全门控拦截：检测到敏感凭据或 PII");
        }
        return Map.of(
                "ownerId", owner,
                "sanitizedText", guardResult.sanitizedText(),
                "detectedPiiCount", guardResult.findings().size(),
                "redactedCount", guardResult.redactedCount(),
                "status", "READY"
        );
    }

    private void validateEndpoint(String endpoint) {
        if (endpoint == null || endpoint.isBlank()) return;
        String normalized = ModelEndpointPolicy.normalize(endpoint, false);
        String host = URI.create(normalized).getHost();
        if (!props.getAllowedHosts().isEmpty() && props.getAllowedHosts().stream().noneMatch(h -> h.equalsIgnoreCase(host))) {
            throw new IllegalArgumentException("语音接口域名不在管理员白名单中");
        }
    }
}
