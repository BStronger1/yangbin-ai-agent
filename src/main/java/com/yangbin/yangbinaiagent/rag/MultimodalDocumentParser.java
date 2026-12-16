package com.yangbin.yangbinaiagent.rag;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import com.yangbin.yangbinaiagent.models.ModelEndpointPolicy;
import com.yangbin.yangbinaiagent.work.VisionImageProcessor;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.config.*;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.annotation.*;
import org.springframework.stereotype.Component;

import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

/** Office/HTML stay in-process. Only PDF and prepared images may use the optional administrator-configured sidecar. */
@Component
public class MultimodalDocumentParser {
    public static final int MAX_INPUT_BYTES = 5 * 1024 * 1024;
    public static final int MAX_RESPONSE_BYTES = 4 * 1024 * 1024;
    public static final String ASSET_ID_PATTERN = "[A-Za-z0-9][A-Za-z0-9_-]{0,79}";
    private static final Set<String> MODALITIES = Set.of("text", "table", "figure", "ocr_page");
    private final ObjectMapper json;
    private final String parserUrl;
    private final long timeoutMs;
    private final boolean parseAllPdf, allowPrivate;

    public record ParsedBlock(String blockId, String modality, int pageNo, String sectionHeading,
                              String caption, String text, String previewAssetId,
                              @JsonInclude(JsonInclude.Include.NON_EMPTY) String sheetName,
                              @JsonInclude(JsonInclude.Include.NON_DEFAULT) int rowStart,
                              @JsonInclude(JsonInclude.Include.NON_DEFAULT) int rowEnd,
                              @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean truncated) {
        public ParsedBlock(String blockId, String modality, int pageNo, String sectionHeading,
                           String caption, String text, String previewAssetId) {
            this(blockId, modality, pageNo, sectionHeading, caption, text, previewAssetId, "", 0, 0, false);
        }
        public ParsedBlock {
            sheetName = Objects.requireNonNullElse(sheetName, "");
            modality = Objects.requireNonNullElse(modality, "text").strip().toLowerCase(Locale.ROOT);
            if (!MODALITIES.contains(modality)) throw new IllegalArgumentException("未知文档模态");
            sectionHeading = Objects.requireNonNullElse(sectionHeading, "");
            caption = Objects.requireNonNullElse(caption, "");
            text = Objects.requireNonNullElse(text, "");
            previewAssetId = Objects.requireNonNullElse(previewAssetId, "");
        }
        @Override public String toString() { return "ParsedBlock[id=" + blockId + ", modality=" + modality + ", page=" + pageNo + "]"; }
    }
    public record PreviewAsset(String assetId, String mime, byte[] bytes) {
        public PreviewAsset { bytes = Objects.requireNonNull(bytes).clone(); }
        @Override public byte[] bytes() { return bytes.clone(); }
        @Override public String toString() { return "PreviewAsset[id=" + assetId + ", mime=" + mime + ", byteCount=" + bytes.length + "]"; }
    }
    public record ParsedDocument(String parseMode, int pageCount, List<ParsedBlock> blocks,
                                 Map<String, PreviewAsset> assets) {
        public ParsedDocument { blocks = List.copyOf(blocks); assets = Map.copyOf(assets); }
    }

    @Autowired
    public MultimodalDocumentParser(ObjectMapper json,
            @Value("${app.rag.multimodal-parser-url:}") String parserUrl,
            @Value("${app.rag.multimodal-parser-timeout-ms:15000}") long timeoutMs,
            @Value("${app.rag.multimodal-parse-all-pdf:false}") boolean parseAllPdf) {
        this(json, parserUrl, timeoutMs, parseAllPdf, true);
    }
    public MultimodalDocumentParser(ObjectMapper json, String parserUrl, long timeoutMs,
                                    boolean parseAllPdf, boolean allowPrivate) {
        this.json = json.copy().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
        this.parserUrl = parserUrl == null ? "" : parserUrl.strip();
        this.timeoutMs = timeoutMs > 0 ? Math.min(timeoutMs, 60_000) : 15_000;
        this.parseAllPdf = parseAllPdf;
        this.allowPrivate = allowPrivate;
    }
    public boolean enabled() { return !parserUrl.isBlank(); }
    public boolean parseAllPdf() { return parseAllPdf; }

    public Optional<ParsedDocument> parse(String filename, String mime, byte[] content) {
        if (OfficeAndRepoIngestParser.supports(filename)) {
            return Optional.of(OfficeAndRepoIngestParser.parse(filename, mime, content));
        }
        if (!enabled() || content == null || content.length == 0 || content.length > MAX_INPUT_BYTES
                || filename == null || filename.length() > 120
                || !Set.of("application/pdf", "image/png", "image/jpeg").contains(Objects.requireNonNullElse(mime, ""))) return Optional.empty();
        if (!OfficeAndRepoIngestParser.matchesBinary(filename, mime, content)) return Optional.empty();
        var pending = new AtomicReference<HttpPost>();
        var task = new FutureTask<Optional<ParsedDocument>>(() -> request(filename, mime, content, pending));
        Thread worker = null;
        try {
            worker = Thread.ofVirtual().name("multimodal-document-parser").start(task);
            return task.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); return Optional.empty();
        } catch (Exception e) { return Optional.empty(); }
        finally {
            if (!task.isDone()) task.cancel(true);
            if (pending.get() != null) pending.get().cancel();
            if (worker != null && worker.isAlive()) worker.interrupt();
        }
    }
    private Optional<ParsedDocument> request(String filename, String mime, byte[] content,
                                             AtomicReference<HttpPost> pending) throws Exception {
        String endpoint = ModelEndpointPolicy.normalize(parserUrl, allowPrivate);
        if (Thread.currentThread().isInterrupted()) return Optional.empty();
        var resolver = new DnsResolver() {
            @Override public InetAddress[] resolve(String host) throws UnknownHostException { return ModelEndpointPolicy.resolve(host, allowPrivate); }
            @Override public String resolveCanonicalHostname(String host) throws UnknownHostException { ModelEndpointPolicy.resolve(host, allowPrivate); return host; }
        };
        var timeout = Timeout.ofMilliseconds(timeoutMs);
        var manager = PoolingHttpClientConnectionManagerBuilder.create().setDnsResolver(resolver)
                .setDefaultConnectionConfig(ConnectionConfig.custom().setConnectTimeout(timeout).setSocketTimeout(timeout).build()).build();
        try (var http = HttpClients.custom().setConnectionManager(manager).disableRedirectHandling()
                .disableAutomaticRetries().disableCookieManagement().disableContentCompression()
                .setDefaultRequestConfig(RequestConfig.custom().setResponseTimeout(timeout).setConnectionRequestTimeout(timeout).build()).build()) {
            var post = new HttpPost(endpoint); pending.set(post);
            if (Thread.currentThread().isInterrupted()) return Optional.empty();
            post.setEntity(new ByteArrayEntity(json.writeValueAsBytes(Map.of("filename", filename, "mime", mime,
                    "content_base64", Base64.getEncoder().encodeToString(content))), ContentType.APPLICATION_JSON));
            post.setHeader("Accept", "application/json");
            return http.execute(post, response -> {
                var entity = response.getEntity();
                if (response.getCode() != 200 || entity == null || entity.getContentLength() > MAX_RESPONSE_BYTES
                        || entity.getContentType() == null || !entity.getContentType().split(";", 2)[0].strip().equalsIgnoreCase("application/json")) {
                    post.cancel(); return Optional.empty();
                }
                byte[] body;
                try (var in = entity.getContent()) {
                    body = in.readNBytes(MAX_RESPONSE_BYTES + 1);
                    // Cancel before stream.close(): a chunked response must not be drained unboundedly.
                    if (body.length > MAX_RESPONSE_BYTES) { post.cancel(); return Optional.empty(); }
                }
                try { return Optional.of(decode(json.readTree(body))); }
                catch (Exception invalid) { return Optional.empty(); }
            });
        }
    }
    private ParsedDocument decode(JsonNode root) throws Exception {
        interrupted();
        fields(root, Set.of("parseMode", "pageCount", "blocks", "assets"));
        String mode = string(root, "parseMode", 40, true);
        if (!Set.of("multimodal_sidecar", "ocr_fallback").contains(mode)) throw invalid();
        int pages = integer(root, "pageCount", 1, 100);
        JsonNode rawBlocks = root.get("blocks"), rawAssets = root.get("assets");
        if (rawBlocks == null || !rawBlocks.isArray() || rawBlocks.isEmpty() || rawBlocks.size() > 1000
                || rawAssets == null || !rawAssets.isObject() || rawAssets.size() > 100) throw invalid();
        var assets = new LinkedHashMap<String, PreviewAsset>();
        var processor = new VisionImageProcessor();
        for (var it = rawAssets.fields(); it.hasNext();) {
            interrupted();
            var entry = it.next(); var node = entry.getValue();
            fields(node, Set.of("assetId", "mime", "content_base64"));
            String id = string(node, "assetId", 80, true), mime = string(node, "mime", 20, true);
            if (!validAssetId(id) || !entry.getKey().equals(id) || !Set.of("image/png", "image/jpeg").contains(mime)) throw invalid();
            byte[] bytes = Base64.getDecoder().decode(string(node, "content_base64", 1400000, true));
            if (bytes.length == 0 || bytes.length > 1024 * 1024) throw invalid();
            var image = processor.prepare(bytes, id + (mime.equals("image/png") ? ".png" : ".jpg"), mime);
            interrupted();
            assets.put(id, new PreviewAsset(id, image.mime(), image.bytes()));
        }
        var blocks = new ArrayList<ParsedBlock>(); var ids = new HashSet<String>(); int total = 0;
        for (var node : rawBlocks) {
            interrupted();
            fields(node, Set.of("blockId", "modality", "pageNo", "sectionHeading", "caption", "text", "previewAssetId"));
            String id = string(node, "blockId", 80, true), modality = string(node, "modality", 20, true).strip().toLowerCase(Locale.ROOT);
            String text = string(node, "text", 60000, false), heading = string(node, "sectionHeading", 1000, false), caption = string(node, "caption", 4000, false);
            String preview = string(node, "previewAssetId", 80, false);
            total += text.length() + heading.length() + caption.length();
            if (!validAssetId(id) || !ids.add(id) || !MODALITIES.contains(modality) || (text.isBlank() && caption.isBlank())
                    || total > 60000 || (!preview.isEmpty() && !assets.containsKey(preview))) throw invalid();
            blocks.add(new ParsedBlock(id, modality, integer(node, "pageNo", 1, pages), heading, caption, text, preview));
        }
        return new ParsedDocument(mode, pages, blocks, assets);
    }
    public static boolean validAssetId(String value) { return value != null && value.matches(ASSET_ID_PATTERN); }
    private static void interrupted() throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Document parser cancelled");
    }
    private static void fields(JsonNode node, Set<String> allowed) {
        if (node == null || !node.isObject()) throw invalid();
        node.fieldNames().forEachRemaining(k -> { if (!allowed.contains(k)) throw invalid(); });
    }
    private static String string(JsonNode node, String key, int max, boolean required) {
        var value = node.get(key);
        if (!required && (value == null || value.isNull())) return "";
        if (value == null || !value.isTextual() || value.textValue().length() > max || value.textValue().indexOf('\0') >= 0
                || required && value.textValue().isBlank()) throw invalid();
        return value.textValue();
    }
    private static int integer(JsonNode node, String key, int min, int max) {
        var value = node.get(key);
        if (value == null || !value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < min || value.intValue() > max) throw invalid();
        return value.intValue();
    }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("解析边车响应格式无效"); }
}
