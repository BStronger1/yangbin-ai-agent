package com.yangbin.yangbinaiagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.config.InternalApiTokenFilter;
import com.yangbin.yangbinaiagent.controller.GovernanceController;
import com.yangbin.yangbinaiagent.governance.*;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Real owner-scoped stores + authentication/MVC; synthetic data, zero model or routing calls. */
class RouterSimulatorTest {
    @TempDir Path dir;
    private final ObjectMapper json = new ObjectMapper();
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-06T12:00:00Z"), ZoneOffset.UTC);
    private final String owner = "a".repeat(32), other = "b".repeat(32), token = "synthetic-wave13-token";
    private final UserContext.User user = new UserContext.User(owner, "user");
    private final String endpoint = "/api/ai/governance/router/simulate";
    private final String valid = "{\"budgetMode\":\"balanced\",\"includeMultimodal\":false}";
    private TaskTraceStore traces;
    private ModelGovernance ledger;
    private int sequence;
    private TaskTraceStore traces() { if (traces == null) traces = new TaskTraceStore(json, dir, clock); return traces; }
    private ModelGovernance ledger() {
        if (ledger == null) ledger = new ModelGovernance(json, dir, clock, new ModelGovernance.Limits(2, 8, 100, 100_000_000, 128));
        return ledger;
    }
    private RouterSimulatorService service() { return new RouterSimulatorService(traces(), ledger(), json, clock); }
    private MockMvc mvc(String internalToken) {
        var controller = new GovernanceController(ledger()); controller.setRouterSimulator(service());
        return MockMvcBuilders.standaloneSetup(controller).addFilters(new InternalApiTokenFilter(internalToken)).build();
    }
    private MockMvc mvc() { return mvc(token); }
    private MockHttpServletRequestBuilder authenticated(String account, String body) {
        return post(endpoint).contextPath("/api").contentType(MediaType.APPLICATION_JSON).content(body)
                .header("X-Internal-Token", token).header("X-User-Id", account).header("X-User-Role", "user");
    }
    private RouterSimulatorService.Simulation simulate(String mode, double threshold, boolean mm, int days) {
        try (var ignored = UserContext.open(user)) { return service().simulateCurrent(new RouterSimulatorService.Request(mode, threshold, mm, days)); }
    }
    private RouterSimulatorService.Scenario scenario(RouterSimulatorService.Simulation result, String id) {
        return result.scenarios().stream().filter(row -> row.id().equals(id)).findFirst().orElseThrow();
    }
    private TaskTraceStore.TraceRecord add(String account, String model, String tier, String task, Long input, Long output, Double confidence, long duration) {
        return addAt(account, model, tier, task, input, output, confidence, duration, clock.millis() - 10_000);
    }
    private TaskTraceStore.TraceRecord addAt(String account, String model, String tier, String task, Long input, Long output, Double confidence, long duration, long start) {
        String id = UUID.nameUUIDFromBytes(("wave13-" + ++sequence).getBytes(StandardCharsets.UTF_8)).toString();
        var meta = new LinkedHashMap<String,Object>(); meta.put("tier", tier); meta.put("intent", task);
        if (confidence != null) meta.put("confidence", confidence);
        if (tier.startsWith("mm_")) meta.put("modality", "multimodal");
        traces().recordSpanAt(account, id, "router", "routing", "SUCCEEDED", start, 0, meta);
        return traces().completeTrace(account, new ModelGovernance.Event(id, id, "test", model, "SUCCEEDED", start,
                duration, 100, input, output, 100, "UNKNOWN"), task, tier, null);
    }
    private void knownFixture() {
        add(owner, "Qwen/Qwen3-4B", "local", "chat", 1_000_000L, 1_000_000L, .9, 100);
        add(owner, "deepseek-v4.1-flash-1017", "flash", "coding", 1_000_000L, 1_000_000L, .8, 200);
        add(owner, "deepseek-v4-pro-0813", "pro", "coding", 1_000_000L, 1_000_000L, .4, 300);
    }

    @Test void fourScenariosUseFrozenTokenArithmeticAndDeterministicSharedDenominators() throws Exception {
        knownFixture(); var result = simulate("balanced", .7, false, 7);
        assertThat(simulate("balanced", .7, false, 7)).isEqualTo(result);
        assertThat(result.scenarios()).extracting(RouterSimulatorService.Scenario::id)
                .containsExactly("always_pro", "always_flash", "current_observed", "simulated_policy");
        assertThat(result.sampleCount()).isEqualTo(3); assertThat(result.knownUsageCount()).isEqualTo(3);
        assertThat(result.unknownUsageCount()).isZero(); assertThat(result.comparableSampleCount()).isEqualTo(3);
        assertThat(scenario(result, "always_pro").estimatedUsd()).isCloseTo(15.84, within(1e-10));
        assertThat(scenario(result, "always_flash").estimatedUsd()).isCloseTo(4.5, within(1e-10));
        assertThat(scenario(result, "current_observed").estimatedUsd()).isCloseTo(6.78, within(1e-10));
        var policy = scenario(result, "simulated_policy");
        assertThat(policy.estimatedUsd()).isCloseTo(8.28, within(1e-10));
        assertThat(policy.estimatedSavingsPctVsPro()).isCloseTo((15.84 - 8.28) / 15.84 * 100, within(1e-10));
        assertThat(policy.tierDistribution()).containsEntry("flash", 2).containsEntry("pro", 1);
        assertThat(scenario(result, "current_observed").estimatedP50LatencyMs()).isEqualTo(200);
        assertThat(scenario(result, "always_pro").estimatedP50LatencyMs()).isEqualTo(300);
        assertThat(scenario(result, "always_flash").estimatedP50LatencyMs()).isEqualTo(200);
        assertThat(policy.estimatedP50LatencyMs()).isEqualTo(200);
        for (var row : result.scenarios()) {
            assertThat(row.tierDistribution().values().stream().mapToInt(Integer::intValue).sum()).isEqualTo(3);
            assertThat(row.latencySampleCount()).isEqualTo(3);
        }
        assertThat(result.disclaimer()).isEqualTo("基于当前账号留存脱敏轨迹与冻结参考单价的离线预演，非供应商实时账单，不替代真实线上灰度");
        assertThat(json.writeValueAsString(result)).doesNotContain(owner, "ownerId", "traceId\"", "prompt", "apiKey");
    }

    @Test void raisingThresholdCannotDecreaseProCountOrCostAndQualityIsConservative() {
        knownFixture();
        for (String mode : List.of("economy", "balanced", "quality")) {
            int previousPro = -1; double previousCost = -1;
            for (double threshold : List.of(0., .4, .7, .8, .9, 1.)) {
                var row = scenario(simulate(mode, threshold, false, 7), "simulated_policy");
                assertThat(row.tierDistribution().get("pro")).isGreaterThanOrEqualTo(previousPro);
                assertThat(row.estimatedUsd()).isGreaterThanOrEqualTo(previousCost);
                previousPro = row.tierDistribution().get("pro"); previousCost = row.estimatedUsd();
            }
        }
        assertThat(scenario(simulate("economy", .7, false, 7), "simulated_policy").tierDistribution()).containsEntry("local", 1);
        assertThat(scenario(simulate("quality", 0, false, 7), "simulated_policy").tierDistribution()).containsEntry("pro", 3);
    }

    @Test void unknownModelsAndMissingUsageRemainSeparateAndNeverBecomeZeroCost() {
        add(owner, "deepseek-v4.1-flash-1017", "flash", "chat", 1_000_000L, 1_000_000L, .9, 100);
        add(owner, "unknown-private-model", "unknown", "chat", 1_000_000L, 1_000_000L, .9, 100);
        add(owner, "deepseek-v4-pro-0813", "pro", "chat", 1_000_000L, null, .9, 100);
        var result = simulate("balanced", .7, false, 7);
        assertThat(result.knownUsageCount()).isEqualTo(2); assertThat(result.unknownUsageCount()).isEqualTo(1);
        assertThat(result.unknownModelCount()).isEqualTo(1); assertThat(result.comparableSampleCount()).isEqualTo(1);
        for (var row : result.scenarios()) { assertThat(row.estimatedUsd()).isNull(); assertThat(row.comparableSampleCount()).isEqualTo(1); }
        var current = scenario(result, "current_observed");
        assertThat(current.unknownCostCount()).isEqualTo(2); assertThat(current.knownCostCount()).isEqualTo(1);
        assertThat(current.estimatedKnownUsd()).isEqualTo(1.5);
        assertThat(current.estimatedSavingsPctVsPro()).isCloseTo((5.28 - 1.5) / 5.28 * 100, within(1e-10));
    }

    @Test void noSamplesAndZeroTokenUsageHaveDifferentMeanings() {
        var empty = simulate("balanced", .7, false, 7);
        for (var row : empty.scenarios()) {
            assertThat(row.estimatedUsd()).isNull(); assertThat(row.estimatedKnownUsd()).isNull();
            assertThat(row.estimatedSavingsPctVsPro()).isNull(); assertThat(row.estimatedP50LatencyMs()).isNull();
        }
        add(owner, "deepseek-v4-pro-0813", "pro", "chat", 0L, 0L, .9, 0);
        for (var row : simulate("balanced", .7, false, 7).scenarios()) {
            assertThat(row.knownUsageCount()).isEqualTo(1); assertThat(row.estimatedUsd()).isZero();
            assertThat(row.estimatedSavingsPctVsPro()).isNull();
        }
    }

    @Test void historicalMissingConfidenceConservativelyPromotesAndUnsafeConfidenceIsDropped() {
        add(owner, "deepseek-v4.1-flash-1017", "flash", "chat", 5L, 2L, null, 50);
        add(owner, "deepseek-v4.1-flash-1017", "flash", "chat", 5L, 2L, 1.1, 50);
        var result = simulate("economy", 0, false, 7);
        assertThat(result.missingConfidenceCount()).isEqualTo(2);
        assertThat(scenario(result, "simulated_policy").tierDistribution()).containsEntry("pro", 2);
        assertThat(result.source().policyMethod()).contains("missing_confidence", "not_production_router_replay");
    }

    @Test void empiricalLatencyRequiresEveryTargetPoolFromSameOwnerWindowAndModality() {
        add(owner, "deepseek-v4.1-flash-1017", "flash", "chat", 10L, 5L, .9, 100);
        add(owner, "deepseek-v4.1-flash-1017", "flash", "coding", 10L, 5L, .9, 300);
        add(other, "deepseek-v4-pro-0813", "pro", "coding", 10L, 5L, .9, 900);
        var result = simulate("economy", .7, false, 7);
        assertThat(scenario(result, "always_pro").estimatedP50LatencyMs()).isNull();
        assertThat(scenario(result, "always_pro").latencySampleCount()).isZero();
        assertThat(scenario(result, "always_flash").estimatedP50LatencyMs()).isEqualTo(200);
        // One hypothetical local sample has no donor. The one flash estimate cannot become an all-sample P50.
        assertThat(scenario(result, "simulated_policy").estimatedP50LatencyMs()).isNull();
        assertThat(scenario(result, "simulated_policy").latencySampleCount()).isEqualTo(1);
        assertThat(result.source().latencyMethod()).contains("no_causal_speedup_or_SLA_guarantee");
    }

    @Test void shadowMultimodalSuggestionNeverOverridesActualObservedModelTier() {
        String id = UUID.randomUUID().toString(); long start = clock.millis() - 1000;
        traces().recordSpanAt(owner, id, "router", "routing", "SUCCEEDED", start, 1,
                Map.of("tier", "mm_local_vlm", "modality", "multimodal", "shadowOnly", true, "applied", false, "confidence", .9));
        traces().completeTrace(owner, new ModelGovernance.Event(id, id, "test", "gpt-5.4", "SUCCEEDED", start, 300,
                100, 10L, 5L, 100, "UNKNOWN"), "single_chart_ui", "mm_local_vlm", null);
        add(owner, "Qwen/Qwen2.5-VL-7B-Instruct", "mm_cloud_vlm", "single_chart_ui", 10L, 5L, .9, 200);
        add(owner, "unknown-private-model", "mm_local_vlm", "single_chart_ui", 10L, 5L, .9, 100);
        var result = simulate("economy", 0, true, 7);
        for (String scenario : List.of("current_observed", "simulated_policy"))
            assertThat(scenario(result, scenario).tierDistribution()).containsEntry("mm_cloud_vlm", 1)
                    .containsEntry("mm_local_vlm", 1).containsEntry("unknown", 1);
    }

    @Test void identicalPricesDoNotPoolFloatingModelAliasesWithDatedModelTimings() {
        add(owner, "deepseek-v4-pro", "pro", "coding", 10L, 5L, .9, 100);
        assertThat(scenario(simulate("quality", 0, false, 7), "always_pro").estimatedP50LatencyMs()).isNull();
        add(owner, "deepseek-v4-pro-0813", "pro", "coding", 10L, 5L, .9, 900);
        assertThat(scenario(simulate("quality", 0, false, 7), "always_pro").estimatedP50LatencyMs()).isEqualTo(900);
        assertThat(scenario(simulate("quality", 0, false, 7), "current_observed").estimatedP50LatencyMs()).isEqualTo(500);
    }

    @Test void recoveredUnknownAndZeroDurationsAreNotLatencyMeasurements() {
        String id = UUID.randomUUID().toString();
        traces().completeTrace(owner, new ModelGovernance.Event(id, id, "test", "deepseek-v4-pro-0813", "UNKNOWN",
                clock.millis() - 1000, 0, 100, null, null, 100, "UNKNOWN"), "coding", "pro", null);
        add(owner, "deepseek-v4-pro-0813", "pro", "coding", 0L, 0L, .9, 0);
        var result = simulate("quality", 0, false, 7);
        assertThat(result.knownUsageCount()).isEqualTo(1);
        assertThat(scenario(result, "current_observed").estimatedKnownUsd()).isZero();
        for (var row : result.scenarios()) {
            assertThat(row.estimatedP50LatencyMs()).isNull(); assertThat(row.latencySampleCount()).isZero();
        }
    }

    @Test void multimodalIsOptionalAndTextBaselinesNeverInventVisionCostOrLatency() {
        add(owner, "gpt-5.4", "mm_cloud_vlm", "visual_code_debug", 1_000L, 100L, .9, 1000);
        assertThat(simulate("balanced", .7, false, 7).sampleCount()).isZero();
        var included = simulate("economy", 0, true, 7);
        assertThat(included.sampleCount()).isEqualTo(1); assertThat(included.comparableSampleCount()).isZero();
        for (var row : included.scenarios()) {
            assertThat(row.estimatedSavingsPctVsPro()).isNull();
            if (row.id().startsWith("always_")) {
                assertThat(row.tierDistribution()).containsEntry(row.id().equals("always_pro") ? "pro" : "flash", 1);
                assertThat(row.estimatedUsd()).isGreaterThan(0); assertThat(row.estimatedP50LatencyMs()).isNull();
                assertThat(row.latencySampleCount()).isZero();
            } else {
                assertThat(row.tierDistribution()).containsEntry("mm_cloud_vlm", 1);
                assertThat(row.estimatedUsd()).isNull(); assertThat(row.estimatedKnownUsd()).isNull();
                assertThat(row.estimatedP50LatencyMs()).isEqualTo(1000);
            }
        }
        assertThat(included.source().costMethod()).contains("no_visual_capability_or_complete_vision_billing_claim");
    }

    @Test void rollingWindowUsesRetainedTimestampsAndDefaultsAreExplicit() throws Exception {
        addAt(owner, "deepseek-v4-pro-0813", "pro", "chat", 10L, 5L, .9, 1, clock.millis() - Duration.ofDays(7).toMillis());
        addAt(owner, "deepseek-v4-pro-0813", "pro", "chat", 10L, 5L, .9, 1, clock.millis() - Duration.ofDays(8).toMillis());
        assertThat(simulate("balanced", .7, false, 7).sampleCount()).isEqualTo(1);
        assertThat(simulate("balanced", .7, false, 30).sampleCount()).isEqualTo(2);
        assertThat(simulate("balanced", .7, false, 1).sampleCount()).isZero();
        mvc().perform(authenticated(owner, valid)).andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.windowDays").value(7)).andExpect(jsonPath("$.confidenceThreshold").value(.7));
    }

    @Test void strictSchemaRejectsEveryCoercionUnknownFieldAndExternalOwner() throws Exception {
        var mvc = mvc();
        for (String invalid : List.of("{}", "[]", "null", valid + " {}", valid.replace("balanced", "BALANCED"),
                valid.replace("false", "\"false\""), valid.replace("false", "null"), valid.replace("false", "0"),
                valid.replace("balanced", "private-prompt"), "{\"budgetMode\":\"balanced\"}",
                "{\"budgetMode\":\"economy\",\"budgetMode\":\"quality\",\"includeMultimodal\":false}"))
            mvc.perform(authenticated(owner, invalid)).andExpect(status().isBadRequest());
        for (String field : List.of("\"confidenceThreshold\":-0.1", "\"confidenceThreshold\":1.1", "\"confidenceThreshold\":null",
                "\"confidenceThreshold\":\"0.7\"", "\"confidenceThreshold\":1e999", "\"windowDays\":0", "\"windowDays\":31",
                "\"windowDays\":1.5", "\"windowDays\":\"7\"", "\"windowDays\":null", "\"windowDays\":2147483648",
                "\"ownerId\":\"" + other + "\"", "\"owner\":\"" + other + "\"", "\"userId\":\"" + other + "\"", "\"unexpected\":true")) {
            var response = mvc.perform(authenticated(owner, valid.substring(0, valid.length() - 1) + "," + field + "}"))
                    .andExpect(status().isBadRequest()).andReturn().getResponse();
            assertThat(Objects.toString(response.getErrorMessage(), "")).doesNotContain(other, "private-prompt");
        }
        for (String key : List.of("ownerId", "owner", "userId", "typo"))
            mvc.perform(authenticated(owner, valid).param(key, other)).andExpect(status().isBadRequest());
        for (String body : List.of(valid.replace("false}", "false,\"confidenceThreshold\":0,\"windowDays\":1}"),
                valid.replace("false}", "false,\"confidenceThreshold\":1,\"windowDays\":30}")))
            mvc.perform(authenticated(owner, body)).andExpect(status().isOk());
    }

    @Test void noLoginInvalidProxyAndTokenlessDevelopmentFailClosedIncludingEncodedPaths() throws Exception {
        var mvc = mvc();
        mvc.perform(post(endpoint).contextPath("/api").contentType(MediaType.APPLICATION_JSON).content(valid)).andExpect(status().isUnauthorized());
        mvc.perform(post(endpoint).contextPath("/api").contentType(MediaType.APPLICATION_JSON).content(valid)
                        .header("X-Internal-Token", "invalid").header("X-User-Id", owner).header("X-User-Role", "user"))
                .andExpect(status().isUnauthorized());
        for (String path : List.of(endpoint, "/api/ai/governance/router;ignored/simulate", "/api/ai/governance/%72outer/simulate", "/api/ai/governance/router/%73imulate"))
            mvc("").perform(post(URI.create(path)).contextPath("/api").contentType(MediaType.APPLICATION_JSON).content(valid))
                    .andExpect(status().isUnauthorized());
        var controller = new GovernanceController(ledger()); controller.setRouterSimulator(service());
        MockMvcBuilders.standaloneSetup(controller).build().perform(post(endpoint).contextPath("/api")
                .contentType(MediaType.APPLICATION_JSON).content(valid)).andExpect(status().isUnauthorized());
    }

    @Test void ownerIsolationIsEnforcedForBothTraceAndLedgerAndTraceIdDeduplication() throws Exception {
        try (var ignored = UserContext.open(user)) {
            var lease = ledger().reserve("test", "deepseek-v4-pro-0813", 100); ledger().finish(lease, 10L, 5L, "SUCCEEDED");
            assertThat(simulate("balanced", .7, false, 7).source().ledgerSupplementCount()).isEqualTo(1);
            traces().completeTrace(owner, ledger().readOnlyRecentEventsCurrent().getFirst(), "chat", "pro", null);
        }
        var result = simulate("balanced", .7, false, 7);
        assertThat(result.sampleCount()).isEqualTo(1); assertThat(result.source().ledgerSupplementCount()).isZero();
        mvc().perform(authenticated(other, valid)).andExpect(status().isOk()).andExpect(jsonPath("$.sampleCount").value(0));
        add(other, "deepseek-v4.1-flash-1017", "flash", "chat", 10L, 5L, .9, 5);
        assertThat(simulate("balanced", .7, false, 7).sampleCount()).isEqualTo(1);
        assertThatThrownBy(UserContext::current).isInstanceOf(IllegalStateException.class);
    }

    @Test void simulationNeverRecoversRunningLedgerCallsWritesFilesMutatesCachesOrCallsModels() throws Exception {
        knownFixture();
        try (var ignored = UserContext.open(user)) { ledger().reserve("test", "deepseek-v4-pro-0813", 100); }
        // A fresh governance instance would recover RUNNING and write the ledger if events()/load() were used.
        ledger = spy(new ModelGovernance(json, dir, clock, new ModelGovernance.Limits(2, 8, 100, 100_000_000, 128)));
        ChatModel model = mock(ChatModel.class); ledger.govern(model, "test", "deepseek-v4-pro-0813");
        var before = files(); var result = simulate("balanced", .7, false, 7); simulate("economy", 1, true, 30);
        assertThat(files()).isEqualTo(before);
        assertThat((Map<?,?>) ReflectionTestUtils.getField(ledger, "days")).isEmpty();
        assertThat((Map<?,?>) ReflectionTestUtils.getField(ledger, "circuits")).isEmpty();
        assertThat((Set<?>) ReflectionTestUtils.getField(ledger, "active")).isEmpty();
        assertThat(result.unknownUsageCount()).isEqualTo(1);
        verify(ledger, never()).events(); verify(ledger, never()).reserve(anyString(), anyString(), anyLong());
        verify(ledger, never()).finish(any(), any(), any(), anyString()); verifyNoInteractions(model);
        assertThat(Files.readString(dir.resolve(owner).resolve("2026-12-06.json"))).contains("RUNNING");
    }
    private Map<String,String> files() throws Exception {
        var snapshot = new TreeMap<String,String>();
        try (var paths = Files.walk(dir)) {
            for (Path path : paths.filter(Files::isRegularFile).toList()) snapshot.put(dir.relativize(path).toString(),
                    Files.getLastModifiedTime(path).toMillis() + ":" + Base64.getEncoder().encodeToString(Files.readAllBytes(path)));
        }
        return snapshot;
    }

    @Test void malformedStorageFailsClosedAndNeverEchoesPrivateContent() throws Exception {
        add(owner, "deepseek-v4-pro-0813", "pro", "chat", 10L, 5L, .9, 10);
        Files.writeString(dir.resolve(owner).resolve("traces.jsonl"), "{\"private\":\"secret@example.test\"}\n");
        var response = mvc().perform(authenticated(owner, valid)).andExpect(status().isServiceUnavailable()).andReturn().getResponse();
        assertThat(response.getContentAsString() + response.getErrorMessage()).doesNotContain("secret@example.test");
    }
}
