package com.yangbin.yangbinaiagent.work;

import com.yangbin.yangbinaiagent.security.PiiGuardService;
import java.util.regex.Pattern;

/** Bounded response-only scrubber. Retains an unfinished ASCII token so split secrets cannot leak. */
final class StreamingDisplayText {
    private static final Pattern TRAILING_TOKEN = Pattern.compile("[A-Za-z0-9.!#$%&'*+/=?^_`{|}~@:\\-]+$");
    private static final Pattern TRAILING_BEARER = Pattern.compile("(?i)\\bBearer[ \\t]+[^\\s]*$");
    private final PiiGuardService guard = new PiiGuardService();
    private final StringBuilder raw = new StringBuilder();
    private String emitted = "";
    StreamingDisplayText() { guard.setMode("redact"); guard.setOutboundEnabled(true); }
    String append(String text, boolean complete) {
        raw.append(text);
        if (raw.length() > 40000) throw new IllegalStateException("回复过长");
        String value = raw.toString(); int end = value.length();
        if (!complete) {
            var token = TRAILING_TOKEN.matcher(value); if (token.find()) end = token.start();
            var bearer = TRAILING_BEARER.matcher(value); if (bearer.find()) end = Math.min(end, bearer.start());
            int key = value.lastIndexOf("-----BEGIN ");
            if (key >= 0 && !value.substring(key).contains("-----END ")) end = Math.min(end, key);
            if (end > 0 && Character.isHighSurrogate(value.charAt(end - 1))) end--;
        }
        String safe = guard.inspectOutbound(value.substring(0, end)).sanitizedText();
        if (!safe.startsWith(emitted)) throw new IllegalStateException("无法安全推送回复");
        String delta = safe.substring(emitted.length()); emitted = safe; return delta;
    }
    String text() { return emitted; }
}
