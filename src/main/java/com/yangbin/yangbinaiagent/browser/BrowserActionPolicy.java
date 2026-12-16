package com.yangbin.yangbinaiagent.browser;

import com.yangbin.yangbinaiagent.models.ModelEndpointPolicy;

import java.net.URI;
import java.util.List;
import java.util.Locale;

/** SSRF, scheme, allowlist, and HITL action policy for controlled browser automation. */
public final class BrowserActionPolicy {
    public enum ActionKind {
        NAVIGATE(false),
        EXTRACT(false),
        SCREENSHOT(false),
        CLICK(true),
        TYPE(true),
        SUBMIT(true);

        private final boolean requiresHitl;

        ActionKind(boolean requiresHitl) {
            this.requiresHitl = requiresHitl;
        }

        public boolean requiresHitl() { return requiresHitl; }

        public static ActionKind parse(String raw) {
            if (raw == null || raw.isBlank()) throw new IllegalArgumentException("Browser action kind required");
            return ActionKind.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        }
    }

    private BrowserActionPolicy() {}

    public static String validatePublicHttpsUrl(String rawUrl, List<String> allowedHosts) {
        if (rawUrl == null || rawUrl.isBlank() || rawUrl.length() > 2048) {
            throw new IllegalArgumentException("无效的目标网页 URL");
        }
        URI uri = URI.create(rawUrl.strip());
        if (!"https".equalsIgnoreCase(uri.getScheme())) {
            throw new IllegalArgumentException("受控浏览器仅允许 HTTPS 目标 URL");
        }
        String normalized = ModelEndpointPolicy.normalize(rawUrl.strip(), false);
        String host = URI.create(normalized).getHost();
        if (allowedHosts != null && !allowedHosts.isEmpty()
                && allowedHosts.stream().noneMatch(h -> h.equalsIgnoreCase(host))) {
            throw new IllegalArgumentException("目标域名不在管理员白名单内: " + host);
        }
        return rawUrl.strip();
    }
}
