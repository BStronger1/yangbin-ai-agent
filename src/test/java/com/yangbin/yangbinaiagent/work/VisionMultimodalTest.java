package com.yangbin.yangbinaiagent.work;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.yangbin.yangbinaiagent.evaluation.ExecutionProvenance;
import com.yangbin.yangbinaiagent.governance.ModelGovernance;
import com.yangbin.yangbinaiagent.governance.TaskTraceStore;
import com.yangbin.yangbinaiagent.models.*;
import com.yangbin.yangbinaiagent.router.*;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.MDC;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.mock.web.MockMultipartFile;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.*;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.zip.CRC32;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** MM-001: generated fixtures, in-memory models and loopback HTTP only; no provider credentials. */
class VisionMultimodalTest {
    @TempDir Path root;
    final ObjectMapper json = new ObjectMapper();
    final UserContext.User owner = new UserContext.User("a".repeat(32), "user");
    final VisionImageProcessor processor = new VisionImageProcessor();

    @Test void scalesWideImageAndPreservesSmallImageWithDeterministicTokenEstimate() throws Exception {
        byte[] wide = png(2560, 1440, false);
        var scaled = processor.prepare(wide, "wide.png", "image/png");
        assertThat(scaled.originalWidth()).isEqualTo(2560);
        assertThat(scaled.originalHeight()).isEqualTo(1440);
        assertThat(scaled.width()).isEqualTo(1280);
        assertThat(scaled.height()).isEqualTo(720);
        assertThat(scaled.resized()).isTrue();
        assertThat(scaled.estimatedVisionTokens()).isEqualTo(1105);
        assertThat(processor.prepare(wide, "wide.png", "image/png").estimatedVisionTokens()).isEqualTo(1105);
        var small = processor.prepare(png(120, 80, false), "small.png", "image/png");
        assertThat(small.width()).isEqualTo(120);
        assertThat(small.height()).isEqualTo(80);
        assertThat(small.resized()).isFalse();
        assertThat(small.estimatedVisionTokens()).isEqualTo(255);
        assertThat(small.preprocessMs()).isNotNegative();
        byte[] first = small.bytes(), expected = first.clone();
        first[0] = 0;
        assertThat(small.bytes()).isEqualTo(expected);
        assertThat(small.toString()).doesNotContain(Base64.getEncoder().encodeToString(expected));
    }

    @Test void redrawStripsPngAncillaryChunksAndJpegExif() throws Exception {
        String marker = "GPS-secret-metadata-fixture";
        byte[] clean = png(48, 32, false);
        byte[] annotated = pngChunk(clean, "tEXt", ("Comment\0" + marker).getBytes(StandardCharsets.ISO_8859_1));
        assertThat(new String(annotated, StandardCharsets.ISO_8859_1)).contains(marker);
        var prepared = processor.prepare(annotated, "metadata.png", "image/png");
        assertThat(new String(prepared.bytes(), StandardCharsets.ISO_8859_1)).doesNotContain(marker, "tEXt");
        assertThat(ImageIO.read(new ByteArrayInputStream(prepared.bytes()))).isNotNull();
        var jpeg = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(48, 32, BufferedImage.TYPE_INT_RGB), "jpeg", jpeg);
        byte[] payload = ("Exif\0\0" + marker).getBytes(StandardCharsets.ISO_8859_1);
        var withExif = new ByteArrayOutputStream();
        withExif.write(jpeg.toByteArray(), 0, 2);
        withExif.write(new byte[]{(byte) 0xff, (byte) 0xe1, (byte) ((payload.length + 2) >> 8), (byte) (payload.length + 2)});
        withExif.write(payload);
        withExif.write(jpeg.toByteArray(), 2, jpeg.size() - 2);
        var result = processor.prepare(withExif.toByteArray(), "photo.jpg", "image/jpeg");
        assertThat(new String(result.bytes(), StandardCharsets.ISO_8859_1)).doesNotContain("Exif", marker);
        assertThat(result.mime()).isEqualTo("image/jpeg");
        assertThat(ImageIO.read(new ByteArrayInputStream(result.bytes()))).isNotNull();
    }

    @Test void rejectsInvalidBytesMismatchedMimeAndPixelBombBeforeDecode() throws Exception {
        assertThatThrownBy(() -> processor.prepare(new byte[]{1, 2, 3}, "bad.png", "image/png")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> processor.prepare(png(10, 10, false), "bad.jpg", "image/jpeg")).isInstanceOf(IllegalArgumentException.class);
        var gif = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(10, 10, BufferedImage.TYPE_INT_RGB), "gif", gif);
        assertThatThrownBy(() -> processor.prepare(gif.toByteArray(), "disguised.png", "image/png")).isInstanceOf(IllegalArgumentException.class);
        byte[] bomb = png(10, 10, false);
        ByteBuffer.wrap(bomb).putInt(16, 20_000_001).putInt(20, 1);
        var crc = new CRC32(); crc.update(bomb, 12, 17);
        ByteBuffer.wrap(bomb).putInt(29, (int) crc.getValue());
        assertThatThrownBy(() -> processor.prepare(bomb, "bomb.png", "image/png")).isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void noisyOpaqueAndTransparentImagesStayWithinByteBudget(boolean alpha) throws Exception {
        var bounded = new VisionImageProcessor(1280, 16 * 1024).prepare(png(800, 600, alpha, true), "noise.png", "image/png");
        assertThat(bounded.bytes().length).isLessThanOrEqualTo(16 * 1024);
        BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(bounded.bytes()));
        assertThat(decoded.getWidth()).isEqualTo(bounded.width());
        assertThat(decoded.getHeight()).isEqualTo(bounded.height());
        assertThat(Math.abs((double) bounded.width() / bounded.height() - 800.0 / 600)).isLessThan(.03);
        if (alpha) {
            assertThat(bounded.mime()).isEqualTo("image/png");
            assertThat(decoded.getColorModel().hasAlpha()).isTrue();
        }
    }

    @Test void visionCapabilitiesAreConservativeAndExplicitMetadataWins() throws Exception {
        for (String model : List.of("gpt-5", "gpt-6-astra", "gpt-4o-mini", "gpt-4.1", "o3", "o4-mini",
                "claude-sonnet-4-6", "claude-opus-4.6", "claude-haiku-4-5", "claude-3-5-sonnet",
                "Qwen/Qwen2.5-VL-72B-Instruct", "qwen3-vl", "kimi-k2.5", "kimi-k2.6", "kimi-k3",
                "glm-4v", "gemini-2.5-flash", "llava-1.6", "internvl3", "minicpm-v-2.6"))
            assertThat(ModelReasoning.visionSupported("openai-compatible", model)).as(model).isTrue();
        for (String model : List.of("deepseek-v4-pro", "deepseek-v4.1-flash", "deepseek-flash", "deepseek-chat",
                "deepseek-reasoner", "qwen3-4b", "Qwen/Qwen3-4B", "unknown-future-model"))
            assertThat(ModelReasoning.visionSupported("openai-compatible", model)).as(model).isFalse();
        assertThat(ModelReasoning.visionSupported("openai", "gpt-5", json.readTree("{\"capabilities\":{\"vision\":false}}"))).isFalse();
        assertThat(ModelReasoning.visionSupported("custom", "unknown", json.readTree("{\"capabilities\":{\"vision\":true}}"))).isTrue();
        assertThat(ModelReasoning.visionSupported("custom", "unknown", json.readTree("{\"modalities\":[\"text\",\"image\"]}"))).isTrue();
        assertThat(ModelReasoning.visionSupported("openai", "gpt-5", json.readTree("{\"modalities\":[\"text\"]}"))).isFalse();
    }

    @Test void realOpenAiLoopbackContractPreservesMediaAcrossInterceptor() throws Exception {
        PrivateChatMultimodalTest.assertOpenAiMultimodalContract();
    }
    @Test void realAnthropicLoopbackContractPreservesMediaAcrossInterceptor() throws Exception {
        PrivateChatMultimodalTest.assertAnthropicMultimodalContract();
    }

    @ParameterizedTest @ValueSource(strings = {"chat", "work"})
    void nativeVisionDeliversMediaSummaryAndContentFreeTrace(String mode) throws Exception {
        try (var scope = UserContext.open(owner); var h = new Harness("gpt-6-astra")) {
            var request = h.input(mode, h.upload("private-image-name.png"));
            try (var correlation = MDC.putCloseable("requestId", "c".repeat(32))) {
                var result = h.chat.send("office", request);
                var turn = result.turns().getLast();
                assertThat(turn.status()).isEqualTo("SUCCEEDED");
                assertThat(turn.visionSummary().mode()).isEqualTo("native_vision");
                assertThat(turn.visionSummary().imageCount()).isEqualTo(1);
                assertThat(turn.visionSummary().resizedCount()).isZero();
                assertThat(turn.visionSummary().estimatedVisionTokens()).isEqualTo(255);
                assertThat(turn.visionSummary().maxWidth()).isEqualTo(120);
                assertThat(turn.visionSummary().maxHeight()).isEqualTo(80);
                assertThat(turn.events()).extracting(PartnerChatService.Event::label).anyMatch(s -> s.contains("进入视觉理解"));
                assertThat(h.observed.get().getInstructions().getFirst().getText())
                        .doesNotContain("或图片识别能力", "图片仅保存预览");
                UserMessage user = (UserMessage) h.observed.get().getInstructions().getLast();
                assertThat(user.getMedia()).hasSize(1);
                assertThat(user.getMedia().getFirst().getMimeType().toString()).isEqualTo("image/png");
                assertThat(h.chat.get("office", result.id()).turns().getLast().visionSummary()).isEqualTo(turn.visionSummary());
                var traces = h.traces.listTraces(owner.id(), null, 10);
                assertThat(traces).hasSize(1);
                assertThat(traces.getFirst().requestId()).isEqualTo("c".repeat(32));
                var span = traces.getFirst().spans().stream().filter(s -> s.kind().equals("vision")).findFirst().orElseThrow();
                assertThat(span.meta()).containsEntry("mode", "native_vision").containsEntry("imageCount", 1L)
                        .containsEntry("estimatedVisionTokens", 255L).containsEntry("maxWidth", 120L);
                assertThat(span.meta().keySet()).containsExactlyInAnyOrder("mode", "imageCount", "resizedCount",
                        "estimatedVisionTokens", "totalBytes", "maxWidth", "maxHeight", "preprocessMs");
                String disk = Files.readString(h.traceDir.resolve(owner.id()).resolve("traces.jsonl"));
                assertThat(disk).doesNotContain("private-image-name", "private-prompt", "image_base64", "data:image", "iVBOR", "bytes", "materialContext");
                assertThat(h.chat.send("office", request)).isEqualTo(result);
                verify(h.delegate, times(1)).call(any(Prompt.class));
            }
        }
    }

    @Test void textModelUsesLoopbackOcrWithoutMediaAndLabelsExtractedText() throws Exception {
        HttpServer server = server();
        AtomicReference<JsonNode> received = new AtomicReference<>();
        server.createContext("/v1/ocr", exchange -> {
            received.set(json.readTree(exchange.getRequestBody()));
            reply(exchange, 200, Map.of("text", "离线提取：发票总额 123 元"));
        });
        try (var scope = UserContext.open(owner); var h = new Harness("deepseek-chat")) {
            h.chat.setVisionFallback(new VisionFallbackClient(json, url(server, "/v1/ocr"), 8000));
            var turn = h.chat.send("office", h.input("chat", h.upload("receipt.png"))).turns().getLast();
            assertThat(turn.status()).isEqualTo("SUCCEEDED");
            assertThat(turn.visionSummary().mode()).isEqualTo("ocr_fallback");
            assertThat(turn.materialContext()).contains("OCR 降级", "发票总额 123 元");
            UserMessage user = (UserMessage) h.observed.get().getInstructions().getLast();
            assertThat(user.getMedia()).isEmpty();
            assertThat(user.getText()).contains("OCR 降级", "离线提取：发票总额 123 元");
            assertThat(received.get().path("mime").asText()).isEqualTo("image/png");
            byte[] sent = Base64.getDecoder().decode(received.get().path("image_base64").asText());
            assertThat(sent.length).isLessThanOrEqualTo(512 * 1024);
            assertThat(ImageIO.read(new ByteArrayInputStream(sent)).getWidth()).isEqualTo(120);
        } finally { server.stop(0); }
    }

    @Test void textModelWithoutOcrIsPreviewOnlyAndLegacyJsonStillLoads() throws Exception {
        try (var scope = UserContext.open(owner); var h = new Harness("deepseek-v4-pro")) {
            var result = h.chat.send("office", h.input("chat", h.upload("preview.png")));
            var turn = result.turns().getLast();
            assertThat(turn.status()).isEqualTo("SUCCEEDED");
            assertThat(turn.visionSummary().mode()).isEqualTo("preview_only");
            assertThat(turn.materialContext()).contains("当前模型不支持视觉输入", "建议切换视觉模型");
            assertThat(((UserMessage) h.observed.get().getInstructions().getLast()).getMedia()).isEmpty();
            ObjectNode legacy = json.valueToTree(result);
            ((ObjectNode) legacy.path("turns").get(0)).remove("visionSummary");
            ((ObjectNode) legacy.path("turns").get(0)).put("futureField", "ignored");
            var loaded = json.treeToValue(legacy, PartnerChatService.Conversation.class);
            assertThat(loaded.turns().getFirst().visionSummary()).isNull();
            assertThat(loaded.turns().getFirst().answer()).isEqualTo("fixture answer");
            assertThat(new PartnerResources.Analysis(List.of(), "legacy").images()).isEmpty();
        }
    }

    @Test void systemFlagDefaultsOffAndActualRouterSnapshotControlsVision() throws Exception {
        try (var scope = UserContext.open(owner); var h = new Harness(null)) {
            var preview = h.chat.send("office", h.input("chat", h.upload("system.png"))).turns().getLast();
            assertThat(preview.visionSummary().mode()).isEqualTo("preview_only");
            h.chat.setSystemModelVisionSupported(true);
            var nativeTurn = h.chat.send("office", h.input("chat", h.upload("enabled.png"))).turns().getLast();
            assertThat(nativeTurn.visionSummary().mode()).isEqualTo("native_vision");
            var router = mock(SmartRouterService.class);
            when(router.isEnabled()).thenReturn(true);
            var decision = new RouterDecision(true, true, false, "general_chat", "deepseek-chat", "deepseek-chat",
                    "flash", .9, .9, .9, 1, "balanced", 0, null, false, Map.of());
            var snapshot = new ModelProfileService.Snapshot("router-flash", "fixture", "deepseek",
                    "http://127.0.0.1", "deepseek-chat", "openai-completions");
            when(router.route(anyString(), anyString(), nullable(String.class), any(ChatModel.class)))
                    .thenReturn(new SmartRouterService.RouteOutcome(h.governed, decision, snapshot));
            h.chat.setSmartRouter(router);
            assertThat(h.chat.send("office", h.input("chat", h.upload("routed.png"))).turns().getLast()
                    .visionSummary().mode()).isEqualTo("preview_only");
        }
    }

    @Test void explicitDiscoveryCapabilitiesOverrideStaticFallbackForActualInput() throws Exception {
        try (var scope = UserContext.open(owner); var declared = new Harness("unknown-vision", true);
             var denied = new Harness("gpt-5", false)) {
            assertThat(declared.chat.send("office", declared.input("chat", declared.upload("declared.png")))
                    .turns().getLast().visionSummary().mode()).isEqualTo("native_vision");
            assertThat(((UserMessage) declared.observed.get().getInstructions().getLast()).getMedia()).hasSize(1);
            assertThat(denied.chat.send("office", denied.input("chat", denied.upload("denied.png")))
                    .turns().getLast().visionSummary().mode()).isEqualTo("preview_only");
            assertThat(((UserMessage) denied.observed.get().getInstructions().getLast()).getMedia()).isEmpty();
        }
    }

    public record UntrustedMode(String prompt) { @Override public String toString() { return "native_vision"; } }
    @Test void visionTraceSanitizerRejectsObjectsAndContentEvenOnReload() throws Exception {
        Path data = root.resolve("sanitizer");
        var traces = new TaskTraceStore(json, data, Clock.systemUTC());
        String requestId = "f".repeat(32);
        traces.recordSpan(owner.id(), requestId, "vision", "vision", "SUCCEEDED", 2,
                Map.of("mode", new UntrustedMode("private-payload"), "prompt", "private-prompt",
                        "bytes", new byte[]{1, 2, 3}, "image_base64", "private-image", "imageCount", 1));
        var event = new ModelGovernance.Event(UUID.randomUUID().toString(), requestId, "test", "fixture",
                "SUCCEEDED", System.currentTimeMillis(), 1, 10, null, null, 10, "UNKNOWN");
        var trace = traces.completeTrace(owner.id(), event, "chat", null, null);
        assertThat(trace.spans().getFirst().meta()).containsOnlyKeys("imageCount");
        assertThat(Files.readString(data.resolve(owner.id()).resolve("traces.jsonl"))).doesNotContain("private-", "prompt", "bytes", "base64");
        assertThat(new TaskTraceStore(json, data, Clock.systemUTC()).getTrace(owner.id(), trace.traceId())
                .spans().getFirst().meta()).containsOnlyKeys("imageCount");
    }

    @Test void optionalTraceFailureAndOcrExceptionDoNotBreakTextConversation() throws Exception {
        try (var scope = UserContext.open(owner); var h = new Harness("deepseek-chat")) {
            var traces = mock(TaskTraceStore.class);
            doThrow(new IllegalStateException("storage unavailable")).when(traces)
                    .recordSpan(anyString(), anyString(), anyString(), anyString(), anyString(), anyLong(), anyMap());
            h.chat.setTraceStore(traces);
            var fallback = mock(VisionFallbackClient.class);
            when(fallback.extractText(any())).thenThrow(new IllegalStateException("OCR private response"));
            h.chat.setVisionFallback(fallback);
            var result = h.chat.send("office", h.input("chat", h.upload("fault.png")));
            assertThat(result.turns().getLast().status()).isEqualTo("SUCCEEDED");
            assertThat(result.turns().getLast().visionSummary().mode()).isEqualTo("preview_only");
            assertThat(json.writeValueAsString(result)).doesNotContain("OCR private response", "storage unavailable");
        }
    }

    @Test void cancellingDuringFirstOcrPreventsRemainingImagesAndModelCall() throws Exception {
        try (var scope = UserContext.open(owner); var h = new Harness("deepseek-chat")) {
            String first = h.upload("first.png"), second = h.upload("second.png");
            var request = new PartnerChatService.Input(UUID.randomUUID().toString(), UUID.randomUUID().toString(),
                    0, "cancel-fixture", "auto", List.of(first, second), null, "chat", null, false);
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var fallback = mock(VisionFallbackClient.class);
            when(fallback.extractText(any())).thenAnswer(call -> {
                entered.countDown();
                assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
                return Optional.of("first OCR");
            });
            h.chat.setVisionFallback(fallback);
            var worker = Executors.newSingleThreadExecutor();
            try {
                var future = worker.submit(() -> {
                    try (var user = UserContext.open(owner)) { return h.chat.send("office", request); }
                });
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                h.chat.cancel("office", request.conversationId());
                release.countDown();
                assertThat(future.get(5, TimeUnit.SECONDS).turns().getLast().status()).isEqualTo("CANCELLED");
                verify(fallback, times(1)).extractText(any());
                verify(h.delegate, never()).call(any(Prompt.class));
            } finally { release.countDown(); worker.shutdownNow(); worker.awaitTermination(5, TimeUnit.SECONDS); }
        }
    }

    @Test void disabledOcrAndRedirectErrorOversizeAndTimeoutFailClosed() throws Exception {
        var image = processor.prepare(png(12, 12, false), "tiny.png", "image/png");
        assertThat(new VisionFallbackClient(json, "", 8000).extractText(image)).isEmpty();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var pool = Executors.newCachedThreadPool();
        server.setExecutor(pool);
        server.start();
        AtomicInteger targetHits = new AtomicInteger();
        server.createContext("/target", e -> { targetHits.incrementAndGet(); reply(e, 200, Map.of("text", "unexpected")); });
        server.createContext("/redirect", e -> { e.getResponseHeaders().set("Location", url(server, "/target")); e.sendResponseHeaders(302, -1); e.close(); });
        server.createContext("/error", e -> reply(e, 500, Map.of("text", "private-error")));
        server.createContext("/long", e -> reply(e, 200, Map.of("text", "文".repeat(7000))));
        server.createContext("/huge", e -> reply(e, 200, Map.of("text", "x".repeat(100000))));
        server.createContext("/bad-json", e -> { byte[] bytes = "not-json".getBytes(StandardCharsets.UTF_8); e.sendResponseHeaders(200, bytes.length); e.getResponseBody().write(bytes); e.close(); });
        CountDownLatch slowEntered = new CountDownLatch(1), release = new CountDownLatch(1);
        server.createContext("/slow", e -> { slowEntered.countDown(); try { release.await(2, TimeUnit.SECONDS); } catch (InterruptedException ex) { Thread.currentThread().interrupt(); } finally { e.close(); } });
        try {
            for (String path : List.of("/redirect", "/error", "/huge", "/bad-json"))
                assertThat(new VisionFallbackClient(json, url(server, path), 8000).extractText(image)).as(path).isEmpty();
            assertThat(targetHits).hasValue(0);
            assertThat(new VisionFallbackClient(json, url(server, "/long"), 8000).extractText(image).orElseThrow()).hasSize(6000);
            long started = System.nanoTime();
            assertThat(new VisionFallbackClient(json, url(server, "/slow"), 250).extractText(image)).isEmpty();
            assertThat(slowEntered.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).isLessThan(2000);
            assertThat(new VisionFallbackClient(json, url(server, "/target"), 8000, false).extractText(image)).isEmpty();
            assertThat(targetHits).hasValue(0);
        } finally { release.countDown(); server.stop(0); pool.shutdownNow(); pool.awaitTermination(3, TimeUnit.SECONDS); }
    }

    @Test void failureAndCancellationPreserveVisionSummaryAndTextOnlyTurnsStayLegacy() throws Exception {
        try (var scope = UserContext.open(owner); var h = new Harness("gpt-5")) {
            var plain = h.chat.send("office", h.input("chat", null)).turns().getLast();
            assertThat(plain.visionSummary()).isNull();
            var request = h.input("chat", h.upload("failed.png"));
            when(h.delegate.call(any(Prompt.class))).thenThrow(new IllegalStateException("private provider failure"));
            var failed = h.chat.send("office", request).turns().getLast();
            assertThat(failed.status()).isEqualTo("FAILED");
            assertThat(failed.visionSummary().mode()).isEqualTo("native_vision");
            var cancellation = h.input("chat", h.upload("cancelled.png"));
            doAnswer(call -> {
                h.chat.cancel("office", cancellation.conversationId());
                return answer();
            }).when(h.delegate).call(any(Prompt.class));
            var cancelled = h.chat.send("office", cancellation).turns().getLast();
            assertThat(cancelled.status()).isEqualTo("CANCELLED");
            assertThat(cancelled.visionSummary().mode()).isEqualTo("native_vision");
        }
    }

    final class Harness implements AutoCloseable {
        final AtomicReference<Prompt> observed = new AtomicReference<>();
        final ChatModel delegate = mock(ChatModel.class);
        final Path traceDir = root.resolve(UUID.randomUUID().toString()).resolve("traces");
        final TaskTraceStore traces = new TaskTraceStore(json, traceDir, Clock.systemUTC());
        final PartnerResources resources;
        final PartnerChatService chat;
        final ChatModel governed;
        Harness(String modelId) throws Exception { this(modelId, null); }
        Harness(String modelId, Boolean declaredVision) throws Exception {
            Path data = root.resolve(UUID.randomUUID().toString());
            WorkCatalog catalog = new WorkCatalog(json);
            var provenance = new ExecutionProvenance("mm001-fixture", "test", "fixture", "");
            var governance = new ModelGovernance(json, data.resolve("governance"), Clock.systemUTC(),
                    new ModelGovernance.Limits(4, 8, 100, 1_000_000, 512));
            governance.setTraceStore(traces);
            governed = governance.govern(delegate, "openai-compatible", Objects.toString(modelId, "fixture"));
            resources = new PartnerResources(json, catalog, data.toString());
            var profiles = mock(ModelProfileService.class);
            var privateModels = mock(PrivateChatModels.class);
            if (modelId != null) {
                var selected = new ModelProfileService.Resolved(new ModelProfileService.Snapshot("fixture", "Fixture",
                        "openai-compatible", "http://127.0.0.1", modelId, "openai-completions"), "fixture-key", true, declaredVision);
                when(profiles.resolve(nullable(String.class), nullable(String.class))).thenReturn(selected);
                when(privateModels.create(selected)).thenReturn(governed);
            }
            chat = new PartnerChatService(json, governed, catalog, new WorkService(json, governed, catalog, provenance, data.toString()),
                    provenance, data.toString(), resources, profiles, privateModels);
            chat.setTraceStore(traces);
            when(delegate.call(any(Prompt.class))).thenAnswer(call -> { observed.set(call.getArgument(0)); return answer(); });
        }
        String upload(String name) throws Exception { return resources.upload("office", new MockMultipartFile("file", name, "image/png", png(120, 80, false))).id(); }
        PartnerChatService.Input input(String mode, String attachment) {
            var brief = mode.equals("work") ? new PartnerChatService.Brief("读图", "报告", "") : null;
            return new PartnerChatService.Input(UUID.randomUUID().toString(), UUID.randomUUID().toString(), 0,
                    "private-prompt: 请解读附件", "auto", attachment == null ? List.of() : List.of(attachment),
                    null, mode, brief, brief != null);
        }
        @Override public void close() { chat.close(); }
    }
    static ChatResponse answer() { return new ChatResponse(List.of(new Generation(new AssistantMessage("fixture answer")))); }
    static byte[] png(int width, int height, boolean alpha) throws IOException { return png(width, height, alpha, false); }
    static byte[] png(int width, int height, boolean alpha, boolean noise) throws IOException {
        BufferedImage image = new BufferedImage(width, height, alpha ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB);
        if (noise) {
            var random = new Random(42);
            for (int y = 0; y < height; y++) for (int x = 0; x < width; x++) image.setRGB(x, y, random.nextInt());
        }
        var out = new ByteArrayOutputStream(); ImageIO.write(image, "png", out); return out.toByteArray();
    }
    static byte[] pngChunk(byte[] png, String type, byte[] payload) throws IOException {
        var out = new ByteArrayOutputStream(); out.write(png, 0, png.length - 12);
        var data = new DataOutputStream(out);
        byte[] name = type.getBytes(StandardCharsets.US_ASCII);
        data.writeInt(payload.length); data.write(name); data.write(payload);
        var crc = new CRC32(); crc.update(name); crc.update(payload); data.writeInt((int) crc.getValue());
        out.write(png, png.length - 12, 12); return out.toByteArray();
    }
    static HttpServer server() throws IOException { var s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0); s.start(); return s; }
    static String url(HttpServer server, String path) { return "http://127.0.0.1:" + server.getAddress().getPort() + path; }
    void reply(HttpExchange exchange, int status, Object payload) throws IOException {
        byte[] bytes = json.writeValueAsBytes(payload);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var out = exchange.getResponseBody()) { out.write(bytes); } finally { exchange.close(); }
    }
}
