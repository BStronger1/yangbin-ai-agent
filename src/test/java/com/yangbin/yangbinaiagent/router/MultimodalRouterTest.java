package com.yangbin.yangbinaiagent.router;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.yangbin.yangbinaiagent.governance.ModelGovernance;
import com.yangbin.yangbinaiagent.governance.TaskTraceStore;
import com.yangbin.yangbinaiagent.models.PrivateChatModels;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.MDC;
import org.springframework.ai.chat.model.ChatModel;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Real loopback HTTP contract; model selection is mocked and never reaches a paid provider. */
class MultimodalRouterTest {
    static final String OCR = SmartRouterClient.MULTIMODAL_MODELS.get(0);
    static final String LOCAL = SmartRouterClient.MULTIMODAL_MODELS.get(1);
    static final String CLOUD = SmartRouterClient.MULTIMODAL_MODELS.get(2);
    static final String REQUEST_ID = "c".repeat(32), OWNER = "a".repeat(32);
    static final String PRIVATE_TEXT = "private multimodal prompt must not be persisted";
    static final SmartRouterClient.MultimodalHint HINT = new SmartRouterClient.MultimodalHint(1, 1280, 720, 765, 12345, true);
    @TempDir Path directory;
    final ObjectMapper json = new ObjectMapper();
    final AtomicInteger multimodalCalls = new AtomicInteger(), textCalls = new AtomicInteger();
    RouterProperties properties;
    SmartRouterClient client;
    HttpServer server;
    ExecutorService serverThreads;
    volatile ObjectNode body;
    volatile JsonNode requestBody;
    volatile String requestId, bodyOverride, echoOverride;
    volatile boolean omitEcho, duplicateEcho;
    volatile int responseStatus = 200;
    volatile long bodyDelayMs;

    @BeforeEach void start() throws Exception {
        body = response(LOCAL);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverThreads = Executors.newCachedThreadPool(); server.setExecutor(serverThreads);
        server.createContext("/v1/route-multimodal", this::multimodalResponse);
        server.createContext("/v1/route", exchange -> {
            textCalls.incrementAndGet(); exchange.getRequestBody().readAllBytes();
            var text = response(SmartRouterClient.MODELS.getFirst());
            text.put("intent", "general_chat_qa"); text.remove("routing_modality"); text.remove("decoding_policy");
            var probabilities = text.putObject("candidate_probs");
            for (String model : SmartRouterClient.MODELS) probabilities.put(model, .25);
            send(exchange, json.writeValueAsBytes(text));
        });
        server.start();
        properties = new RouterProperties();
        properties.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort()); properties.setTimeoutMs(2000);
        client = new SmartRouterClient(properties, json);
    }

    @AfterEach void close() {
        MDC.remove("requestId");
        if (client != null) client.close();
        if (server != null) server.stop(0);
        if (serverThreads != null) serverThreads.shutdownNow();
    }

    ObjectNode response(String model) {
        var result = json.createObjectNode();
        result.put("intent", "single_chart_ui").put("raw_model_id", model).put("chosen_model", model)
                .put("tier", SmartRouterClient.tierFor(model)).put("promoted", false)
                .put("route_confidence", .9).put("joint_confidence", .9).put("router_latency_ms", 7.5)
                .put("budget_mode", "balanced").put("estimated_saving_pct", 25)
                .put("routing_modality", "multimodal").put("decoding_policy", "eu_decode")
                .put("calibration_temperature", 2.0).putNull("fallback_reason");
        var raw = result.putObject("candidate_probs"); var calibrated = result.putObject("calibrated_probs");
        for (String candidate : SmartRouterClient.MULTIMODAL_MODELS) { raw.put(candidate, .25); calibrated.put(candidate, .25); }
        return result;
    }

    void multimodalResponse(HttpExchange exchange) throws IOException {
        multimodalCalls.incrementAndGet(); requestBody = json.readTree(exchange.getRequestBody());
        requestId = exchange.getRequestHeaders().getFirst("X-Request-Id");
        if (!omitEcho) exchange.getResponseHeaders().add("X-Request-Id", echoOverride == null ? requestId : echoOverride);
        if (duplicateEcho) exchange.getResponseHeaders().add("X-Request-Id", requestId);
        send(exchange, bodyOverride == null ? json.writeValueAsBytes(body) : bodyOverride.getBytes(StandardCharsets.UTF_8));
    }

    void send(HttpExchange exchange, byte[] bytes) throws IOException {
        try {
            exchange.getResponseHeaders().set("Content-Type", "application/json"); exchange.sendResponseHeaders(responseStatus, bytes.length);
            if (bodyDelayMs > 0) try { Thread.sleep(bodyDelayMs); } catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
            exchange.getResponseBody().write(bytes);
        } finally { exchange.close(); }
    }

    SmartRouterService service(PrivateChatModels factory) {
        return new SmartRouterService(properties, client, factory);
    }
    void enabled() { properties.setEnabled(true); properties.setMultimodalEnabled(true); }
    SmartRouterClient.Response route() throws Exception { return client.routeMultimodal(PRIVATE_TEXT, "balanced", HINT); }
    void rejected(String reason) {
        assertThatThrownBy(this::route).isInstanceOf(SmartRouterClient.Failure.class).hasMessage(reason);
    }

    @Test void defaultsPreserveTextTiersAndDisabledPathMakesNoCalls() {
        assertThat(properties.isMultimodalEnabled()).isFalse();
        assertThat(properties.getTiers()).containsKeys("local", "flash", "pro", "mm_ocr_text", "mm_local_vlm", "mm_cloud_vlm");
        assertThat(properties.getTiers().values()).noneMatch(RouterProperties.Tier::configured);
        var fallback = mock(ChatModel.class); var router = service(mock(PrivateChatModels.class));
        properties.setEnabled(true);
        assertThat(router.routeMultimodal(PRIVATE_TEXT, "chat", "balanced", HINT, fallback).decision()).isNull();
        properties.setEnabled(false); properties.setMultimodalEnabled(true);
        assertThat(router.isMultimodalEnabled()).isFalse();
        assertThat(router.routeMultimodal(PRIVATE_TEXT, "chat", "balanced", HINT, fallback).model()).isSameAs(fallback);
        assertThat(multimodalCalls).hasValue(0);
    }

    @Test void sendsOnlyStructuralMetadataAndExactRequestId() throws Exception {
        MDC.put("requestId", REQUEST_ID);
        assertThat(route().tier()).isEqualTo("mm_local_vlm");
        assertThat(requestId).isEqualTo(REQUEST_ID);
        assertThat(requestBody.properties()).extracting(Map.Entry::getKey).containsExactlyInAnyOrder("request", "budget_mode", "modality_meta");
        assertThat(requestBody.path("modality_meta")).isEqualTo(json.valueToTree(Map.of("image_count", 1, "max_width", 1280,
                "max_height", 720, "estimated_vision_tokens", 765, "total_bytes", 12345, "ocr_available", true)));
        assertThat(requestBody.toString()).doesNotContain("base64", "image_url", "data:");
        assertThat(textCalls).hasValue(0);
    }

    @Test void invalidMdcIsReplacedAndResponseCorrelationMustMatchExactly() throws Exception {
        MDC.put("requestId", "unsafe\r\nheader"); route(); assertThat(requestId).matches("[a-f0-9]{32}");
        omitEcho = true; rejected("invalid_schema"); omitEcho = false;
        echoOverride = "d".repeat(32); rejected("invalid_schema"); echoOverride = null;
        duplicateEcho = true; rejected("invalid_schema");
    }

    @ParameterizedTest @ValueSource(strings = {"mm_ocr_text", "mm_local_vlm", "mm_cloud_vlm"})
    void acceptsEachTier(String tier) throws Exception {
        body = response(Map.of("mm_ocr_text", OCR, "mm_local_vlm", LOCAL, "mm_cloud_vlm", CLOUD).get(tier));
        assertThat(route().tier()).isEqualTo(tier);
    }

    @Test void verifiesNonuniformTemperatureMathAndProbabilitySum() throws Exception {
        double[] probabilities = {.6, .25, .14, .01}; double temperature = 4.18340745390001, sum = 0;
        for (double value : probabilities) sum += Math.pow(value, 1.0 / temperature);
        body.put("calibration_temperature", temperature);
        for (int index = 0; index < probabilities.length; index++) {
            String model = SmartRouterClient.MULTIMODAL_MODELS.get(index);
            ((ObjectNode) body.path("candidate_probs")).put(model, probabilities[index]);
            ((ObjectNode) body.path("calibrated_probs")).put(model, Math.pow(probabilities[index], 1.0 / temperature) / sum);
        }
        assertThat(route().chosenModel()).isEqualTo(LOCAL);
        ((ObjectNode) body.path("calibrated_probs")).put(LOCAL, .25); rejected("invalid_schema");
        body = response(LOCAL);
        ((ObjectNode) body.path("candidate_probs")).put(OCR, .2); body.put("calibration_temperature", 1);
        for (String candidate : SmartRouterClient.MULTIMODAL_MODELS)
            ((ObjectNode) body.path("calibrated_probs")).put(candidate, body.path("candidate_probs").path(candidate).asDouble() / .95);
        rejected("invalid_schema");
    }

    @Test void enforcesAbstentionAndOcrAvailabilityWithoutChangingCalibratedDistribution() throws Exception {
        body.put("intent", "out_of_scope_or_unsafe"); rejected("invalid_schema");
        body.put("chosen_model", "abstain").put("tier", "abstain"); assertThat(route().tier()).isEqualTo("abstain");
        body.put("promoted", true); rejected("invalid_schema");
        body = response("abstain"); assertThat(route().tier()).isEqualTo("abstain");
        body.putObject("calibrated_probs"); rejected("invalid_schema");
        body = response(OCR);
        var unavailable = new SmartRouterClient.MultimodalHint(1, 100, 100, 85, 120, false);
        assertThatThrownBy(() -> client.routeMultimodal("fixture", "balanced", unavailable)).hasMessage("invalid_schema");
        body.put("chosen_model", LOCAL).put("tier", "mm_local_vlm").put("promoted", true);
        assertThat(client.routeMultimodal("fixture", "balanced", unavailable).tier()).isEqualTo("mm_local_vlm");
    }

    @ParameterizedTest @ValueSource(strings = {"modality", "policy", "intent", "tier", "budget", "promoted", "unknown_model", "temperature", "candidate"})
    void rejectsInconsistentSchema(String fault) {
        switch (fault) {
            case "modality" -> body.put("routing_modality", "text");
            case "policy" -> body.remove("decoding_policy");
            case "intent" -> body.put("intent", "general_chat_qa");
            case "tier" -> body.put("tier", "local");
            case "budget" -> body.put("budget_mode", "quality");
            case "promoted" -> body.put("promoted", true);
            case "unknown_model" -> body.put("chosen_model", "untrusted-model");
            case "temperature" -> body.put("calibration_temperature", 0);
            case "candidate" -> ((ObjectNode) body.path("candidate_probs")).put("untrusted", .1);
            default -> throw new AssertionError(fault);
        }
        rejected("invalid_schema");
    }

    @Test void boundsBodyRejectsDuplicateJsonAndDoesNotReadHttpErrorBodies() {
        bodyOverride = " ".repeat(65537); rejected("invalid_response");
        bodyOverride = "{\"intent\":\"single_chart_ui\",\"intent\":\"ocr_text_screenshot\"}"; rejected("invalid_response");
        responseStatus = 503; bodyDelayMs = 1000; properties.setTimeoutMs(200); rejected("http_status_503");
    }

    @Test void timeoutCoversAStalledBodyAfterHeaders() {
        properties.setTimeoutMs(100); bodyDelayMs = 1000;
        long started = System.nanoTime(); rejected("timeout");
        assertThat((System.nanoTime() - started) / 1_000_000).isLessThan(1500);
    }

    @Test void invalidHintsAreRejectedBeforeNetworkAndVeryThinValidImagesRemainSupported() throws Exception {
        for (var invalid : List.of(new SmartRouterClient.MultimodalHint(0, 1, 1, 1, 1, true),
                new SmartRouterClient.MultimodalHint(4, 1, 1, 1, 1, true), new SmartRouterClient.MultimodalHint(1, 1, 1, 0, 1, true),
                new SmartRouterClient.MultimodalHint(1, 1, 1, 1, 3 * 1024 * 1024 + 1, true)))
            assertThatThrownBy(() -> client.routeMultimodal("fixture", "balanced", invalid)).hasMessage("invalid_schema");
        assertThat(multimodalCalls).hasValue(0);
        assertThat(client.routeMultimodal("fixture", "balanced",
                new SmartRouterClient.MultimodalHint(1, 20_000_000, 1, 6_650_000, 12345, true)).tier()).isEqualTo("mm_local_vlm");
    }

    @Test void sharesShadowCanaryCircuitAndGovernanceAndPersistsSafeTrace() throws Exception {
        enabled(); properties.setShadowOnly(true);
        var factory = mock(PrivateChatModels.class); var selected = mock(ChatModel.class); var fallback = mock(ChatModel.class);
        when(factory.create(any())).thenReturn(selected);
        var tier = properties.getTiers().get("mm_local_vlm"); tier.setModel(LOCAL); tier.setBaseUrl(properties.getBaseUrl());
        var router = service(factory); var traces = new TaskTraceStore(json, directory, Clock.systemUTC());
        var governance = mock(ModelGovernance.class); router.setTraceStore(traces); router.setGovernance(governance);
        try (var scope = UserContext.open(new UserContext.User(OWNER, "user"))) {
            MDC.put("requestId", REQUEST_ID);
            var shadow = router.routeMultimodal(PRIVATE_TEXT, "chat", "balanced", HINT, fallback);
            assertThat(shadow.model()).isSameAs(fallback); assertThat(shadow.decision().shadowOnly()).isTrue();
            assertThat(shadow.decision().routingModality()).isEqualTo("multimodal"); verifyNoInteractions(factory);
            properties.setCanaryUsers(OWNER);
            var applied = router.routeMultimodal(PRIVATE_TEXT, "chat", "balanced", HINT, fallback);
            assertThat(applied.model()).isSameAs(selected); assertThat(applied.decision().applied()).isTrue();
            assertThat(applied.snapshot().baseUrl()).isEmpty();
            verify(governance, times(2)).recordRouterLatency(REQUEST_ID, 7.5);
            var event = new ModelGovernance.Event(UUID.randomUUID().toString(), REQUEST_ID, "openai-compatible", LOCAL,
                    "SUCCEEDED", System.currentTimeMillis(), 10, 100, 10L, 5L, 100, "UNKNOWN", 2L, 2.0, 7.5);
            var trace = traces.completeTrace(OWNER, event, "model_call", null, null);
            assertThat(trace.routerTier()).isEqualTo("mm_local_vlm"); assertThat(trace.taskType()).isEqualTo("single_chart_ui");
            assertThat(trace.spans().getFirst().meta()).containsEntry("modality", "multimodal").containsEntry("tier", "mm_local_vlm");
            assertThat(new TaskTraceStore(json, directory, Clock.systemUTC()).getTrace(OWNER, trace.traceId()).model()).isEqualTo(LOCAL);
            assertThat(Files.readString(directory.resolve(OWNER).resolve("traces.jsonl"))).doesNotContain(PRIVATE_TEXT);
            assertThat(router.status()).containsEntry("multimodalEnabled", true).containsEntry("multimodalTierCounts", Map.of("mm_local_vlm", 2L))
                    .containsEntry("canaryAppliedCount", 1L).containsEntry("shadowObservedCount", 1L);
            properties.setCircuitFailureThreshold(1); responseStatus = 503;
            assertThat(router.routeMultimodal(PRIVATE_TEXT, "chat", "balanced", HINT, fallback).decision().fallbackReason()).isEqualTo("http_status_503");
            assertThat(router.route("text fixture", "chat", "balanced", fallback).decision().fallbackReason()).isEqualTo("circuit_open");
        }
    }

    @Test void oldJsonAndConstructorRemainTextAndTextEndpointKeepsLegacyPolicy() throws Exception {
        var old = new RouterDecision(true, false, false, "general_chat_qa", null, null, null, 0, 0, 0, 0,
                "balanced", 0, null, false, Map.of());
        assertThat(old.routingModality()).isEqualTo("text");
        var historical = (ObjectNode) json.valueToTree(old); historical.remove("routingModality"); historical.put("futureField", "ignored");
        assertThat(json.treeToValue(historical, RouterDecision.class).routingModality()).isEqualTo("text");
        assertThat(client.route("text fixture", "balanced").tier()).isEqualTo("local"); assertThat(textCalls).hasValue(1);
        assertThat(multimodalCalls).hasValue(0);
    }

    @Test void feedbackPersistsMultimodalEscalationAndRejectsUnknownCategories() throws Exception {
        var store = new RouterFeedbackStore(json, directory, Clock.systemUTC());
        store.record(OWNER, REQUEST_ID, null, "mm_ocr_text", "mm_local_vlm", "ocr_text_screenshot", "balanced", "user_escalate_retry");
        store.record(OWNER, REQUEST_ID, null, "mm_local_vlm", "mm_cloud_vlm", "visual_code_debug", "quality", "quality_low");
        var restored = new RouterFeedbackStore(json, directory, Clock.systemUTC());
        assertThat(restored.recent(OWNER)).extracting(RouterFeedbackStore.FeedbackEntry::requestedTier).containsExactly("mm_cloud_vlm", "mm_local_vlm");
        assertThat(restored.summary(OWNER)).containsEntry("escalationByTier", Map.of("mm_ocr_text", 1L, "mm_local_vlm", 1L));
        assertThatThrownBy(() -> store.record(OWNER, REQUEST_ID, null, "mm_local_vlm", "external", "visual_code_debug", "quality", "other"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(Files.readString(directory.resolve(OWNER).resolve("router-feedback.jsonl"))).doesNotContain(PRIVATE_TEXT);
    }

    @ParameterizedTest @ValueSource(strings = {"mm_local_vlm", "mm_cloud_vlm"})
    void retryEnforcesRequestedMinimumWithoutInventingConfidenceOrSavings(String minimumTier) {
        enabled(); body = response(OCR);
        var factory = mock(PrivateChatModels.class); var selected = mock(ChatModel.class); var fallback = mock(ChatModel.class);
        when(factory.create(any())).thenReturn(selected);
        var configuration = properties.getTiers().get(minimumTier);
        configuration.setBaseUrl(properties.getBaseUrl()); configuration.setModel("fixture-retry");
        var outcome = service(factory).routeMultimodalForRetry(PRIVATE_TEXT, "chat", "balanced", HINT, fallback, minimumTier);
        assertThat(outcome.model()).isSameAs(selected);
        assertThat(outcome.decision().tier()).isEqualTo(minimumTier);
        assertThat(outcome.decision().rawModel()).isEqualTo(OCR);
        assertThat(outcome.decision().chosenModel()).isEqualTo(minimumTier.equals("mm_local_vlm") ? LOCAL : CLOUD);
        assertThat(outcome.decision().promoted()).isTrue();
        assertThat(outcome.decision().estimatedSavingPct()).isZero();
        assertThat(outcome.decision().routeConfidence()).isEqualTo(.9);
        assertThat(outcome.decision().candidateProbs()).hasSize(4).containsEntry(OCR, .25);
        assertThat(outcome.decision().applied()).isTrue(); assertThat(multimodalCalls).hasValue(1);
    }

    @Test void retryKeepsAnAlreadyStrongerEuChoiceAndComputesPromotionAgainstRawModel() {
        enabled(); body = response(CLOUD);
        var factory = mock(PrivateChatModels.class); var fallback = mock(ChatModel.class);
        when(factory.create(any())).thenReturn(mock(ChatModel.class));
        var configuration = properties.getTiers().get("mm_cloud_vlm");
        configuration.setBaseUrl(properties.getBaseUrl()); configuration.setModel("fixture-retry");
        var outcome = service(factory).routeMultimodalForRetry(PRIVATE_TEXT, "chat", "balanced", HINT, fallback, "mm_local_vlm");
        assertThat(outcome.decision().chosenModel()).isEqualTo(CLOUD); assertThat(outcome.decision().promoted()).isFalse();
        assertThat(outcome.decision().estimatedSavingPct()).isZero();
    }

    @ParameterizedTest @ValueSource(strings = {"abstain", "unsafe", "shadow", "unconfigured", "http_error", "circuit_open", "disabled"})
    void retryNeverBypassesAbstentionShadowConfigurationCircuitOrFeatureFlag(String guard) {
        enabled(); body = response(OCR);
        var factory = mock(PrivateChatModels.class); var fallback = mock(ChatModel.class); var router = service(factory);
        var configuration = properties.getTiers().get("mm_cloud_vlm");
        configuration.setBaseUrl(properties.getBaseUrl()); configuration.setModel("fixture-retry");
        switch (guard) {
            case "abstain" -> body = response("abstain");
            case "unsafe" -> body.put("intent", "out_of_scope_or_unsafe").put("chosen_model", "abstain").put("tier", "abstain");
            case "shadow" -> properties.setShadowOnly(true);
            case "unconfigured" -> configuration.setModel("");
            case "http_error", "circuit_open" -> responseStatus = 503;
            case "disabled" -> properties.setMultimodalEnabled(false);
            default -> throw new AssertionError(guard);
        }
        if (guard.equals("circuit_open")) {
            properties.setCircuitFailureThreshold(1);
            router.routeMultimodal(PRIVATE_TEXT, "chat", "balanced", HINT, fallback);
        }
        var outcome = router.routeMultimodalForRetry(PRIVATE_TEXT, "chat", "balanced", HINT, fallback, "mm_cloud_vlm");
        assertThat(outcome.model()).isSameAs(fallback); verifyNoInteractions(factory);
        if (guard.equals("disabled")) {
            assertThat(outcome.decision()).isNull(); assertThat(multimodalCalls).hasValue(0); return;
        }
        assertThat(outcome.decision().applied()).isFalse();
        if (guard.equals("shadow")) {
            assertThat(outcome.decision().shadowOnly()).isTrue(); assertThat(outcome.decision().chosenModel()).isEqualTo(OCR);
            assertThat(outcome.decision().estimatedSavingPct()).isEqualTo(25);
        } else {
            String expected = switch (guard) {
                case "abstain", "unsafe" -> "router_abstain";
                case "unconfigured" -> "tier_unconfigured";
                case "circuit_open" -> "circuit_open";
                default -> "http_status_503";
            };
            assertThat(outcome.decision().fallbackReason()).isEqualTo(expected);
        }
        assertThat(multimodalCalls).hasValue(1);
    }

    @Test void retryStillHonorsCanaryAndRejectsUntrustedMinimumTiersBeforeHttp() {
        enabled(); properties.setShadowOnly(true); properties.setCanaryUsers(OWNER); body = response(OCR);
        var factory = mock(PrivateChatModels.class); var selected = mock(ChatModel.class); var fallback = mock(ChatModel.class);
        when(factory.create(any())).thenReturn(selected);
        var configuration = properties.getTiers().get("mm_local_vlm");
        configuration.setBaseUrl(properties.getBaseUrl()); configuration.setModel("fixture-retry");
        var router = service(factory);
        for (String invalid : Arrays.asList(null, "", "local", "mm_ocr_text", "abstain", "external"))
            assertThatThrownBy(() -> router.routeMultimodalForRetry(PRIVATE_TEXT, "chat", "balanced", HINT, fallback, invalid))
                    .isInstanceOf(IllegalArgumentException.class).hasMessage("Invalid multimodal retry tier");
        assertThat(multimodalCalls).hasValue(0);
        try (var scope = UserContext.open(new UserContext.User(OWNER, "user"))) {
            var outcome = router.routeMultimodalForRetry(PRIVATE_TEXT, "chat", "balanced", HINT, fallback, "mm_local_vlm");
            assertThat(outcome.model()).isSameAs(selected); assertThat(outcome.decision().shadowOnly()).isFalse();
            assertThat(outcome.decision().applied()).isTrue(); assertThat(outcome.decision().tier()).isEqualTo("mm_local_vlm");
            assertThat(router.status()).containsEntry("canaryAppliedCount", 1L);
        }
    }
}
