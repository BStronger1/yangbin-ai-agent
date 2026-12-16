package com.yangbin.yangbinaiagent.channel;

import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Constant-time HMAC-SHA256 webhook signature, clock-skew window & replay nonce verifier.
 */
@Component
public class ChannelSignatureVerifier {
    private static final int MAX_NONCES = 4096;
    private final Map<String, Long> seenNonces = new ConcurrentHashMap<>();

    public static String signBase64(String secret, long timestampSec, String rawBody) {
        if (secret == null || secret.isBlank()) throw new IllegalArgumentException("Signing material required");
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            String canonical = timestampSec + "\n" + (rawBody == null ? "" : rawBody);
            byte[] digest = mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(digest);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC calculation failed", e);
        }
    }

    public boolean verifyAndConsume(String platform, String secret, long timestampSec, String nonce,
                                    String providedSignature, String rawBody, long replayWindowSeconds) {
        if (secret == null || secret.isBlank() || nonce == null || nonce.isBlank() || providedSignature == null || providedSignature.isBlank()) {
            return false;
        }
        long nowSec = Instant.now().getEpochSecond();
        if (Math.abs(nowSec - timestampSec) > Math.max(10, replayWindowSeconds)) {
            return false;
        }
        String expected = signBase64(secret, timestampSec, rawBody);
        boolean sigMatch = MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                providedSignature.trim().getBytes(StandardCharsets.UTF_8));
        if (!sigMatch) {
            return false;
        }
        pruneExpired(nowSec, replayWindowSeconds);
        String nonceKey = (platform == null ? "unknown" : platform.toLowerCase()) + ":" + nonce.trim();
        return seenNonces.putIfAbsent(nonceKey, nowSec) == null;
    }

    private void pruneExpired(long nowSec, long replayWindowSeconds) {
        if (seenNonces.size() <= MAX_NONCES && nowSec % 17 != 0) return;
        Iterator<Map.Entry<String, Long>> it = seenNonces.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Long> e = it.next();
            if (Math.abs(nowSec - e.getValue()) > replayWindowSeconds) it.remove();
        }
    }
}
