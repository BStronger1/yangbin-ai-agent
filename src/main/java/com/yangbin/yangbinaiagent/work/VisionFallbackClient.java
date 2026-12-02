package com.yangbin.yangbinaiagent.work;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.models.ModelEndpointPolicy;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Optional administrator-configured OCR. Never retries, redirects or logs image/text payloads. */
@Component
public class VisionFallbackClient {
    public static final long DEFAULT_TIMEOUT_MS = 8000;
    public static final int MAX_TEXT_CHARS = 6000;
    private static final int MAX_RESPONSE_BYTES = 64 * 1024;
    private static final int MAX_REQUEST_IMAGE_BYTES = 8 * 1024 * 1024;
    private final ObjectMapper json;
    private final String ocrUrl;
    private final long timeoutMs;
    private final boolean allowPrivate;

    @Autowired
    public VisionFallbackClient(ObjectMapper json, @Value("${app.vision.ocr-url:}") String ocrUrl,
            @Value("${app.vision.ocr-timeout-ms:8000}") long timeoutMs) {
        // This URL is server configuration, never a user-provided model endpoint.
        this(json, ocrUrl, timeoutMs, true);
    }

    /** Tests may apply the stricter public-endpoint policy, using the same transport DNS checks. */
    public VisionFallbackClient(ObjectMapper json, String ocrUrl, long timeoutMs, boolean allowPrivate) {
        this.json = json.copy().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
        this.ocrUrl = ocrUrl == null ? "" : ocrUrl.strip();
        this.timeoutMs = timeoutMs > 0 ? Math.min(timeoutMs, 60_000L) : DEFAULT_TIMEOUT_MS;
        this.allowPrivate = allowPrivate;
    }

    public boolean enabled() { return !ocrUrl.isBlank(); }

    public Optional<String> extractText(VisionImageProcessor.PreparedImage image) {
        // No URL means no DNS resolution, client creation, worker thread or network request.
        if (!enabled() || image == null) return Optional.empty();
        var pendingRequest = new AtomicReference<HttpPost>();
        var task = new FutureTask<Optional<String>>(() -> request(image, pendingRequest));
        Thread worker = null;
        try {
            worker = Thread.ofVirtual().name("vision-ocr").start(task);
            // Bound the whole call, including DNS resolution and a body that stalls after headers.
            return task.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (Exception e) {
            return Optional.empty();
        } finally {
            if (!task.isDone()) task.cancel(true);
            HttpPost request = pendingRequest.get();
            if (request != null) request.cancel();
            if (worker != null && worker.isAlive()) worker.interrupt();
        }
    }

    private Optional<String> request(VisionImageProcessor.PreparedImage image,
            AtomicReference<HttpPost> pendingRequest) throws Exception {
        if (!Set.of("image/png", "image/jpeg").contains(image.mime())) return Optional.empty();
        byte[] bytes = image.bytes();
        if (bytes.length == 0 || bytes.length > MAX_REQUEST_IMAGE_BYTES) return Optional.empty();
        String endpoint = ModelEndpointPolicy.normalize(ocrUrl, allowPrivate);
        if (Thread.currentThread().isInterrupted()) return Optional.empty();
        var resolver = new DnsResolver() {
            @Override public InetAddress[] resolve(String host) throws UnknownHostException {
                return ModelEndpointPolicy.resolve(host, allowPrivate);
            }
            @Override public String resolveCanonicalHostname(String host) throws UnknownHostException {
                ModelEndpointPolicy.resolve(host, allowPrivate);
                return host;
            }
        };
        var timeout = Timeout.ofMilliseconds(timeoutMs);
        var manager = PoolingHttpClientConnectionManagerBuilder.create().setDnsResolver(resolver)
                .setDefaultConnectionConfig(ConnectionConfig.custom().setConnectTimeout(timeout)
                        .setSocketTimeout(timeout).build()).build();
        try (var http = HttpClients.custom().setConnectionManager(manager)
                .disableRedirectHandling().disableAutomaticRetries().disableCookieManagement()
                .disableContentCompression().setDefaultRequestConfig(RequestConfig.custom()
                        .setResponseTimeout(timeout).setConnectionRequestTimeout(timeout).build()).build()) {
            var post = new HttpPost(endpoint);
            pendingRequest.set(post);
            if (Thread.currentThread().isInterrupted()) return Optional.empty();
            byte[] payload = json.writeValueAsBytes(Map.of("id", bounded(image.id(), 100),
                    "name", bounded(image.name(), 100), "mime", image.mime(),
                    "image_base64", Base64.getEncoder().encodeToString(bytes)));
            post.setEntity(new ByteArrayEntity(payload, ContentType.APPLICATION_JSON));
            post.setHeader("Accept", "application/json");
            return http.execute(post, response -> {
                if (response.getCode() < 200 || response.getCode() >= 300 || response.getEntity() == null) {
                    post.cancel();
                    return Optional.empty();
                }
                var entity = response.getEntity();
                if (entity.getContentLength() > MAX_RESPONSE_BYTES) {
                    post.cancel();
                    return Optional.empty();
                }
                byte[] body;
                try (var input = entity.getContent()) {
                    body = input.readNBytes(MAX_RESPONSE_BYTES + 1);
                    if (body.length > MAX_RESPONSE_BYTES) {
                        post.cancel();
                        return Optional.empty();
                    }
                }
                JsonNode root = json.readTree(body);
                if (root == null || !root.isObject()) return Optional.empty();
                JsonNode text = root.path("text");
                if (!text.isTextual()) text = root.path("data").path("text");
                if (!text.isTextual() || text.textValue().isBlank()) return Optional.empty();
                return Optional.of(bounded(text.textValue().strip(), MAX_TEXT_CHARS));
            });
        }
    }

    private static String bounded(String text, int limit) {
        if (text.length() <= limit) return text;
        int end = limit;
        if (Character.isHighSurrogate(text.charAt(end - 1)) && Character.isLowSurrogate(text.charAt(end))) end--;
        return text.substring(0, end);
    }
}
