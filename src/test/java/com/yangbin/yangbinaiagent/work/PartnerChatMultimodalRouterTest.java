package com.yangbin.yangbinaiagent.work;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.yangbin.yangbinaiagent.evaluation.ExecutionProvenance;
import com.yangbin.yangbinaiagent.controller.AssistantController;
import com.yangbin.yangbinaiagent.governance.ModelGovernance;
import com.yangbin.yangbinaiagent.governance.TaskTraceStore;
import com.yangbin.yangbinaiagent.models.ModelProfileService;
import com.yangbin.yangbinaiagent.models.PrivateChatModels;
import com.yangbin.yangbinaiagent.router.*;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.mock.web.MockMultipartFile;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** MM-003 execution closure: real loopback routing/OCR, generated PNGs, in-memory model calls. */
class PartnerChatMultimodalRouterTest {
    @TempDir Path root;
    final ObjectMapper json = new ObjectMapper();
    final UserContext.User owner = new UserContext.User("a".repeat(32), "user");

    @ParameterizedTest @ValueSource(strings = {"mm_ocr_text", "mm_local_vlm", "mm_cloud_vlm"})
    void appliedTierControlsOcrVersusNativeMediaAndOnlyMetadataReachesRouter(String tier) throws Exception {
        try (var scope = UserContext.open(owner); var h = new Harness(tier)) {
            // OCR must override a vision-capable default; VLM tiers must override a text-only default.
            h.chat.setSystemModelVisionSupported(tier.equals("mm_ocr_text"));
            var input = h.input(true);
            var turn = h.chat.send("office", input).turns().getLast();
            assertThat(turn.status()).isEqualTo("SUCCEEDED");
            assertThat(turn.routerDecision().applied()).isTrue();
            assertThat(turn.routerDecision().routingModality()).isEqualTo("multimodal");
            assertThat(turn.routerDecision().tier()).isEqualTo(tier);
            UserMessage message = (UserMessage) h.selectedPrompt.get().getInstructions().getLast();
            if (tier.equals("mm_ocr_text")) {
                assertThat(h.ocrCalls.get()).isEqualTo(1);
                assertThat(message.getMedia()).isEmpty();
                assertThat(message.getText()).contains("OCR 降级", "合成票据 123 元");
                assertThat(turn.visionSummary().mode()).isEqualTo("ocr_fallback");
            } else {
                assertThat(h.ocrCalls.get()).isZero();
                assertThat(message.getMedia()).hasSize(1);
                assertThat(turn.visionSummary().mode()).isEqualTo("native_vision");
            }
            verify(h.defaultDelegate, never()).call(any(Prompt.class));
            var request = h.routeRequest.get();
            assertThat(request.size()).isEqualTo(3);
            assertThat(request.path("request").asText()).isEqualTo(input.text());
            assertThat(request.path("modality_meta").size()).isEqualTo(6);
            assertThat(request.path("modality_meta").path("image_count").asInt()).isEqualTo(1);
            assertThat(request.path("modality_meta").path("max_width").asInt()).isEqualTo(120);
            assertThat(request.path("modality_meta").path("max_height").asInt()).isEqualTo(80);
            assertThat(request.path("modality_meta").path("estimated_vision_tokens").asInt()).isEqualTo(255);
            assertThat(request.path("modality_meta").path("ocr_available").asBoolean()).isTrue();
            assertThat(request.toString()).doesNotContain("base64", "data:image", "private-image", "iVBOR");
            assertThat(h.requestId.get()).isEqualTo(input.requestId().replace("-", ""));
            var trace = h.traces.listTraces(owner.id(), null, 10).getFirst();
            var routerSpan = trace.spans().stream().filter(s -> s.kind().equals("router")).findFirst().orElseThrow();
            assertThat(routerSpan.meta()).containsEntry("modality", "multimodal").containsEntry("tier", tier);
            assertThat(trace.routerTier()).isEqualTo(tier);
            assertThat(h.chat.send("office", input).turns().getLast()).isEqualTo(turn);
            assertThat(h.routeCalls.get()).isEqualTo(1);
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void shadowAndCanaryKeepExecutionIsolated(boolean canary) throws Exception {
        try (var scope = UserContext.open(owner); var h = new Harness("mm_cloud_vlm")) {
            h.properties.setShadowOnly(true);
            if (canary) h.properties.setCanaryUsers(owner.id());
            var turn = h.chat.send("office", h.input(true)).turns().getLast();
            assertThat(turn.status()).isEqualTo("SUCCEEDED");
            assertThat(turn.routerDecision().applied()).isEqualTo(canary);
            assertThat(turn.routerDecision().shadowOnly()).isEqualTo(!canary);
            assertThat(turn.visionSummary().mode()).isEqualTo(canary ? "native_vision" : "ocr_fallback");
            assertThat(h.selectedPrompt.get() != null).isEqualTo(canary);
            assertThat(h.defaultPrompt.get() != null).isEqualTo(!canary);
            assertThat(h.ocrCalls.get()).isEqualTo(canary ? 0 : 1);
        }
    }

    @ParameterizedTest @ValueSource(strings = {"abstain", "http_error", "unconfigured"})
    void abstentionAndFailuresPreservePhaseOneNativeVision(String failure) throws Exception {
        try (var scope = UserContext.open(owner); var h = new Harness("abstain".equals(failure) ? "abstain" : "mm_ocr_text")) {
            h.chat.setSystemModelVisionSupported(true);
            if (failure.equals("http_error")) h.httpStatus = 503;
            if (failure.equals("unconfigured")) h.properties.getTiers().get("mm_ocr_text").setModel("");
            var turn = h.chat.send("office", h.input(true)).turns().getLast();
            assertThat(turn.status()).isEqualTo("SUCCEEDED");
            assertThat(turn.routerDecision().applied()).isFalse();
            assertThat(turn.routerDecision().routingModality()).isEqualTo("multimodal");
            assertThat(turn.visionSummary().mode()).isEqualTo("native_vision");
            assertThat(((UserMessage) h.defaultPrompt.get().getInstructions().getLast()).getMedia()).hasSize(1);
            assertThat(h.selectedPrompt.get()).isNull();
            assertThat(h.ocrCalls.get()).isZero();
        }
    }

    @Test void missingOcrIsReportedAndCannotSelectAnUnexecutableOcrTier() throws Exception {
        try (var scope = UserContext.open(owner); var h = new Harness("mm_ocr_text")) {
            h.chat.setVisionFallback(null);
            var turn = h.chat.send("office", h.input(true)).turns().getLast();
            assertThat(h.routeRequest.get().path("modality_meta").path("ocr_available").asBoolean()).isFalse();
            assertThat(turn.routerDecision().applied()).isFalse();
            assertThat(turn.routerDecision().fallbackReason()).isEqualTo("invalid_schema");
            assertThat(turn.visionSummary().mode()).isEqualTo("preview_only");
            assertThat(h.selectedPrompt.get()).isNull();
        }
    }

    @Test void textAndDisabledMultimodalKeepTheLegacyRoute() throws Exception {
        try (var scope = UserContext.open(owner); var h = new Harness("mm_cloud_vlm")) {
            var plain = h.chat.send("office", h.input(false)).turns().getLast();
            assertThat(plain.status()).isEqualTo("SUCCEEDED");
            assertThat(plain.routerDecision().routingModality()).isEqualTo("text");
            assertThat(h.textCalls.get()).isEqualTo(1);
            assertThat(h.routeCalls.get()).isZero();
            h.properties.setMultimodalEnabled(false);
            var image = h.chat.send("office", h.input(true)).turns().getLast();
            assertThat(image.status()).isEqualTo("SUCCEEDED");
            assertThat(image.routerDecision().routingModality()).isEqualTo("text");
            assertThat(image.visionSummary().mode()).isEqualTo("ocr_fallback");
            assertThat(h.textCalls.get()).isEqualTo(2);
            assertThat(h.routeCalls.get()).isZero();
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void privateModelBypassesBothRouters(boolean explicit) throws Exception {
        try (var scope = UserContext.open(owner); var h = new Harness("mm_cloud_vlm")) {
            var snapshot = new ModelProfileService.Snapshot("private", "fixture", "openai-compatible", h.url(), "fixture", "openai-completions");
            when(h.profiles.resolve(nullable(String.class), nullable(String.class)))
                    .thenReturn(new ModelProfileService.Resolved(snapshot, "fixture", true, true));
            var original = h.input(true);
            var input = new PartnerChatService.Input(original.conversationId(), original.requestId(), 0,
                    original.text(), "auto", original.attachmentIds(), explicit ? "private" : null,
                    "chat", null, false, null, "balanced");
            var turn = h.chat.send("office", input).turns().getLast();
            assertThat(turn.status()).isEqualTo("SUCCEEDED");
            assertThat(turn.routerDecision()).isNull();
            assertThat(turn.visionSummary().mode()).isEqualTo("native_vision");
            assertThat(h.routeCalls.get()).isZero();
            assertThat(h.textCalls.get()).isZero();
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void unavailableSystemModelDoesNotBindUploadsToAnUncreatedConversation(boolean image) throws Exception {
        try (var scope = UserContext.open(owner); var h = new Harness("mm_local_vlm")) {
            var original = h.input(image);
            String attachment = image ? original.attachmentIds().getFirst()
                    : h.resources.upload("office", new MockMultipartFile("file", "notes.txt", "text/plain", "fixture".getBytes())).id();
            var request = new PartnerChatService.Input(original.conversationId(), original.requestId(), 0,
                    original.text(), "auto", List.of(attachment), null, "chat", null, false, null, "balanced");
            var unavailable = new com.yangbin.yangbinaiagent.models.UnconfiguredChatModel();
            var catalog = new WorkCatalog(json);var provenance = new ExecutionProvenance("mm003", "fixture", "fixture", "");
            String directory = root.resolve("unconfigured").toString();
            var chat = new PartnerChatService(json, unavailable, catalog,
                    new WorkService(json, unavailable, catalog, provenance, directory), provenance, directory, h.resources);
            try {
                assertThatThrownBy(() -> chat.send("office", request)).isInstanceOf(IllegalArgumentException.class);
                assertThat(h.resources.get("office", attachment).conversationId()).isNull();
                assertThat(h.resources.get("office", attachment).turnId()).isNull();
            } finally { chat.close(); }
            var retry = new PartnerChatService.Input(UUID.randomUUID().toString(), UUID.randomUUID().toString(), 0,
                    original.text(), "auto", List.of(attachment), null, "chat", null, false, null, "balanced");
            assertThat(h.chat.send("office", retry).turns().getLast().status()).isEqualTo("SUCCEEDED");
        }
    }

    @ParameterizedTest @ValueSource(strings = {"chat", "work"})
    void retryEndpointActuallyExecutesBothEscalationsAndIsIdempotent(String mode) throws Exception {
        try (var scope = UserContext.open(owner); var h = new Harness("mm_ocr_text")) {
            h.configure("mm_local_vlm");h.configure("mm_cloud_vlm");
            var original = h.input(true);
            var initial = new PartnerChatService.Input(original.conversationId(), original.requestId(), 0,
                    original.text(), "auto", original.attachmentIds(), null, mode,
                    mode.equals("work") ? new PartnerChatService.Brief("检查图片", "解释", "不执行命令") : null, mode.equals("work"), null, "balanced");
            var conversation = h.chat.send("office", initial);
            var source = conversation.turns().getLast();
            var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(new AssistantController(h.chat)).build();
            String endpoint = "/ai/assistant/partners/office/conversations/" + conversation.id() + "/router-retry";
            String localId = UUID.randomUUID().toString();
            var body = Map.of("requestId", localId, "expectedRevision", 1, "turnId", source.id());
            for (int repeat = 0; repeat < 2; repeat++) {
                mvc.perform(post(endpoint).param("mode", mode).contentType("application/json").content(json.writeValueAsBytes(body)))
                        .andExpect(status().isAccepted());
            }
            var local = completed(h, conversation.id());
            assertThat(local.turns()).hasSize(2);
            assertThat(local.turns().getFirst()).isEqualTo(source);
            var retry = local.turns().getLast();
            assertThat(retry.retryOfTurnId()).isEqualTo(source.id());
            assertThat(retry.routerDecision().tier()).isEqualTo("mm_local_vlm");
            assertThat(retry.visionSummary().mode()).isEqualTo("native_vision");
            assertThat(retry.text()).isEqualTo(source.text());
            assertThat(retry.attachments()).isEqualTo(source.attachments());
            assertThat(retry.brief()).isEqualTo(source.brief());
            assertThat(retry.modelProfileId()).isEqualTo("system");
            assertThat(h.routeCalls.get()).isEqualTo(2);
            String cloudId = UUID.randomUUID().toString();
            mvc.perform(post(endpoint).param("mode", mode).contentType("application/json").content(json.writeValueAsBytes(
                    Map.of("requestId", cloudId, "expectedRevision", 2, "turnId", retry.id())))).andExpect(status().isAccepted());
            var cloud = completed(h, conversation.id());
            assertThat(cloud.turns()).hasSize(3);
            assertThat(cloud.turns().getLast().routerDecision().tier()).isEqualTo("mm_cloud_vlm");
            assertThat(cloud.turns().getLast().retryOfTurnId()).isEqualTo(localId);
            assertThat(h.routeCalls.get()).isEqualTo(3);
            assertThat(h.ocrCalls.get()).isEqualTo(1);
            verify(h.selectedDelegate, times(3)).call(any(Prompt.class));
            mvc.perform(post(endpoint).param("mode", mode).contentType("application/json").content(json.writeValueAsBytes(
                    Map.of("requestId", UUID.randomUUID().toString(), "expectedRevision", 3, "turnId", cloudId))))
                    .andExpect(status().isBadRequest());
            assertThat(h.chat.get("office", conversation.id()).turns()).hasSize(3);
        }
    }

    @Test void retryRejectsChangedOwnerModeRevisionShadowAndUnconfiguredTargetWithoutNewTurn() throws Exception {
        try (var scope = UserContext.open(owner); var h = new Harness("mm_ocr_text")) {
            var original = h.input(true);var result = h.chat.send("office", original);
            String id = result.id(), source = original.requestId();
            assertThatThrownBy(() -> h.chat.retryStronger("office", id, "work", UUID.randomUUID().toString(), 1, source))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> h.chat.retryStronger("office", id, "chat", UUID.randomUUID().toString(), 0, source))
                    .isInstanceOf(IllegalStateException.class);
            try (var another = UserContext.open(new UserContext.User("b".repeat(32), "user"))) {
                assertThatThrownBy(() -> h.chat.retryStronger("office", id, "chat", UUID.randomUUID().toString(), 1, source))
                        .isInstanceOf(IllegalArgumentException.class);
            }
            assertThatThrownBy(() -> h.chat.retryStronger("office", id, "chat", UUID.randomUUID().toString(), 1, source))
                    .isInstanceOf(IllegalStateException.class);
            h.configure("mm_local_vlm");h.properties.setShadowOnly(true);
            assertThatThrownBy(() -> h.chat.retryStronger("office", id, "chat", UUID.randomUUID().toString(), 1, source))
                    .isInstanceOf(IllegalStateException.class);
            h.properties.setMultimodalEnabled(false);
            assertThatThrownBy(() -> h.chat.retryStronger("office", id, "chat", UUID.randomUUID().toString(), 1, source))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(h.chat.get("office", id).turns()).hasSize(1);
            verify(h.selectedDelegate, times(1)).call(any(Prompt.class));
        }
    }

    PartnerChatService.Conversation completed(Harness h, String id) throws Exception {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        PartnerChatService.Conversation conversation;
        do {
            conversation = h.chat.get("office", id);
            if (!conversation.turns().getLast().status().equals("RUNNING")) break;
            Thread.sleep(20);
        } while (System.nanoTime() < deadline);
        assertThat(conversation.turns().getLast().status()).isEqualTo("SUCCEEDED");
        return conversation;
    }

    final class Harness implements AutoCloseable {
        final RouterProperties properties = new RouterProperties();
        final HttpServer server;
        final SmartRouterClient client;
        final SmartRouterService router;
        final TaskTraceStore traces;
        final PartnerResources resources;
        final PartnerChatService chat;
        final ModelProfileService profiles = mock(ModelProfileService.class);
        final ChatModel defaultDelegate = mock(ChatModel.class), selectedDelegate = mock(ChatModel.class);
        final AtomicReference<Prompt> selectedPrompt = new AtomicReference<>(), defaultPrompt = new AtomicReference<>();
        final AtomicReference<JsonNode> routeRequest = new AtomicReference<>();
        final AtomicReference<String> requestId = new AtomicReference<>();
        final AtomicInteger routeCalls = new AtomicInteger(), textCalls = new AtomicInteger(), ocrCalls = new AtomicInteger();
        volatile int httpStatus = 200;
        Harness(String tier) throws Exception {
            Path data = root.resolve(UUID.randomUUID().toString());
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/v1/route-multimodal", e -> {
                routeCalls.incrementAndGet();routeRequest.set(json.readTree(e.getRequestBody()));
                requestId.set(e.getRequestHeaders().getFirst("X-Request-Id"));
                e.getResponseHeaders().set("X-Request-Id", requestId.get());
                Map<String,Object> reply = new LinkedHashMap<>();
                String chosen = switch (tier) { case "mm_ocr_text" -> SmartRouterClient.MULTIMODAL_MODELS.get(0);
                    case "mm_local_vlm" -> SmartRouterClient.MULTIMODAL_MODELS.get(1);
                    case "mm_cloud_vlm" -> SmartRouterClient.MULTIMODAL_MODELS.get(2); default -> "abstain"; };
                Map<String,Double> probs = new LinkedHashMap<>();
                for (String model : SmartRouterClient.MULTIMODAL_MODELS) probs.put(model, model.equals(chosen) ? .88 : .04);
                reply.put("routing_modality", "multimodal");reply.put("intent", tier.equals("abstain") ? "out_of_scope_or_unsafe" : "single_chart_ui");
                reply.put("raw_model_id", chosen);reply.put("chosen_model", chosen);reply.put("tier", tier);
                reply.put("route_confidence", .88);reply.put("joint_confidence", .8);reply.put("router_latency_ms", 1.5);
                reply.put("budget_mode", routeRequest.get().path("budget_mode").asText());reply.put("estimated_saving_pct", 0);
                reply.put("promoted", false);reply.put("decoding_policy", "eu_decode");reply.put("calibration_temperature", 1);
                reply.put("candidate_probs", probs);reply.put("calibrated_probs", probs);reply.put("fallback_reason", null);
                reply(e, httpStatus, reply);
            });
            server.createContext("/v1/route", e -> { textCalls.incrementAndGet();reply(e, 503, Map.of()); });
            server.createContext("/ocr", e -> { ocrCalls.incrementAndGet();json.readTree(e.getRequestBody());reply(e, 200, Map.of("text", "合成票据 123 元")); });
            server.start();
            properties.setEnabled(true);properties.setMultimodalEnabled(true);properties.setBaseUrl(url());properties.setTimeoutMs(3000);
            if (!tier.equals("abstain")) {
                var configuration = properties.getTiers().get(tier);
                configuration.setBaseUrl(url() + "/v1");configuration.setModel("fixture");
            }
            traces = new TaskTraceStore(json, data.resolve("traces"), Clock.systemUTC());
            var governance = new ModelGovernance(json, data.resolve("governance"), Clock.systemUTC(),
                    new ModelGovernance.Limits(4, 8, 100, 1_000_000, 512));
            governance.setTraceStore(traces);
            ChatModel defaultModel = governance.govern(defaultDelegate, "openai-compatible", "fixture");
            ChatModel selectedModel = governance.govern(selectedDelegate, "openai-compatible", "fixture");
            when(defaultDelegate.call(any(Prompt.class))).thenAnswer(c -> { defaultPrompt.set(c.getArgument(0));return answer(); });
            when(selectedDelegate.call(any(Prompt.class))).thenAnswer(c -> { selectedPrompt.set(c.getArgument(0));return answer(); });
            var factory = mock(PrivateChatModels.class);when(factory.create(any())).thenReturn(selectedModel);
            client = new SmartRouterClient(properties, json);router = new SmartRouterService(properties, client, factory);
            router.setTraceStore(traces);router.setGovernance(governance);
            var catalog = new WorkCatalog(json);var provenance = new ExecutionProvenance("mm003", "fixture", "fixture", "");
            resources = new PartnerResources(json, catalog, data.toString());
            chat = new PartnerChatService(json, defaultModel, catalog, new WorkService(json, defaultModel, catalog, provenance, data.toString()),
                    provenance, data.toString(), resources, profiles, factory);
            chat.setSmartRouter(router);chat.setTraceStore(traces);chat.setVisionFallback(new VisionFallbackClient(json, url() + "/ocr", 3000));
        }
        String url() { return "http://127.0.0.1:" + server.getAddress().getPort(); }
        void configure(String tier) {
            var configuration = properties.getTiers().get(tier);
            configuration.setBaseUrl(url() + "/v1");configuration.setModel("fixture");
        }
        PartnerChatService.Input input(boolean image) throws IOException {
            List<String> attachments = List.of();
            if (image) {
                var bytes = new ByteArrayOutputStream();ImageIO.write(new BufferedImage(120, 80, BufferedImage.TYPE_INT_RGB), "png", bytes);
                attachments = List.of(resources.upload("office", new MockMultipartFile("file", "private-image.png", "image/png", bytes.toByteArray())).id());
            }
            return new PartnerChatService.Input(UUID.randomUUID().toString(), UUID.randomUUID().toString(), 0,
                    "请检查附件的布局", "auto", attachments, null, "chat", null, false, null, "balanced");
        }
        @Override public void close() { chat.close();client.close();server.stop(0); }
    }
    static ChatResponse answer() { return new ChatResponse(List.of(new Generation(new AssistantMessage("offline fixture")))); }
    void reply(HttpExchange exchange, int status, Object payload) throws IOException {
        byte[] bytes = json.writeValueAsBytes(payload);exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var out = exchange.getResponseBody()) { out.write(bytes); } finally { exchange.close(); }
    }
}
