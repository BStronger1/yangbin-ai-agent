package com.yangbin.yangbinaiagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.yangbin.yangbinaiagent.config.InternalApiTokenFilter;
import com.yangbin.yangbinaiagent.controller.GovernanceController;
import com.yangbin.yangbinaiagent.governance.*;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Offline fixtures exercise real storage, authentication filter, MVC binding and export bytes. */
class GovernanceAnalyticsAndQueryTest {
    @TempDir Path dir;
    private final ObjectMapper json = new ObjectMapper();
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-04T00:00:00Z"), ZoneOffset.UTC);
    private final String owner = "a".repeat(32), other = "b".repeat(32), token = "synthetic-wave8-filter-token";
    private final UserContext.User user = new UserContext.User(owner, "user");
    private int sequence;
    private TaskTraceStore traces;
    private ModelGovernance ledger;
    private TaskTraceStore traces() {
        if (traces == null) traces = new TaskTraceStore(json, dir, clock);
        return traces;
    }
    private ModelGovernance ledger() {
        if (ledger == null) ledger = new ModelGovernance(json, dir, clock, new ModelGovernance.Limits(2, 8, 100, 100_000_000, 128));
        return ledger;
    }
    private GovernanceAnalyticsService service() { return new GovernanceAnalyticsService(traces(), ledger(), json); }
    private MockMvc mvc(String internalToken) {
        var controller = new GovernanceController(ledger());
        controller.setTraceStore(traces()); controller.setAnalyticsService(service());
        return MockMvcBuilders.standaloneSetup(controller).addFilters(new InternalApiTokenFilter(internalToken)).build();
    }
    private MockMvc mvc() { return mvc(token); }
    private MockHttpServletRequestBuilder authenticated(String path, String account) {
        return get("/api/ai/governance" + path).contextPath("/api").header("X-Internal-Token", token)
                .header("X-User-Id", account).header("X-User-Role", "user");
    }
    private JsonNode response(MockMvc mvc, String path) throws Exception {
        return json.readTree(mvc.perform(authenticated(path, owner)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }
    private JsonNode analytics() throws Exception { return response(mvc(), "/analytics"); }
    private JsonNode bucket(JsonNode root, String group, String key, String value) {
        for (JsonNode row : root.path(group)) if (row.path(key).asText().equals(value)) return row;
        throw new AssertionError("Missing " + group + "/" + value + " in " + root);
    }
    private TaskTraceStore.TraceRecord add(String account, String status, String tier, String task, String failure,
                                            long duration, Long ttft, Double router, String... kinds) {
        String id = UUID.nameUUIDFromBytes(("wave8-" + (++sequence)).getBytes(StandardCharsets.UTF_8)).toString();
        long start = clock.millis() - 100_000 + sequence;
        for (String kind : kinds) traces().recordSpanAt(account, id, kind, kind, status, start, 10, Map.of());
        // Include router inside the overall interval to keep expected total duration exact.
        if (router != null) traces().recordSpanAt(account, id, "router", "routing", "SUCCEEDED", start, Math.round(router), Map.of("tier", tier));
        var event = new ModelGovernance.Event(id, id, "test", "fixture", status, start, duration, 100,
                3L, 2L, 5, "UNKNOWN", ttft, null, router);
        return traces().completeTrace(account, event, task, tier, failure);
    }
    private TaskTraceStore.TimedTaskSpan dag(String kind, String name, long offset, long duration) {
        return new TaskTraceStore.TimedTaskSpan(kind, name, "SUCCEEDED", clock.millis() - 10_000 + offset, duration, Map.of());
    }

    @Test void combinationFilteringPaginationAndOwnerFacetsAreExact() throws Exception {
        var first = add(owner, "FAILED", "flash", "work", "timeout", 300, 15L, null, "pii_guard", "verify");
        var last = add(owner, "FAILED", "flash", "work", "timeout", 500, 20L, null, "pii_guard", "verify");
        add(owner, "SUCCEEDED", "local", "chat", null, 100, null, null, "rag");
        add(other, "FAILED", "mm_cloud_vlm", "visual_code_debug", "tool_error", 999, null, null, "vision");
        var mvc = mvc();
        var query = authenticated("/traces/query", owner).param("status", "FAILED").param("routerTier", "flash")
                .param("taskType", "work").param("failureCategory", "timeout").param("spanKind", "pii_guard")
                .param("minDurationMs", "200").param("limit", "1").param("offset", "1");
        var node = json.readTree(mvc.perform(query).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(node.path("totalMatched").asInt()).isEqualTo(2);
        assertThat(node.path("returnedCount").asInt()).isEqualTo(1);
        assertThat(node.path("offset").asInt()).isEqualTo(1); assertThat(node.path("limit").asInt()).isEqualTo(1);
        assertThat(node.path("items").get(0).path("traceId").asText()).isEqualTo(first.traceId());
        assertThat(node.path("availableFacets").toString()).contains("pii_guard", "local", "chat").doesNotContain("mm_cloud_vlm", "visual_code_debug", "vision", "tool_error");
        var defaults = response(mvc, "/traces/query");
        assertThat(defaults.path("items").get(0).path("traceId").asText()).isNotEqualTo(last.traceId());
        assertThat(defaults.path("limit").asInt()).isEqualTo(50); assertThat(defaults.path("offset").asInt()).isZero();
        mvc.perform(authenticated("/traces/query", owner).param("offset", "2000000000"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalMatched").value(3)).andExpect(jsonPath("$.returnedCount").value(0));
        // Original binary abnormal filter retains its array response and existing semantics.
        mvc.perform(authenticated("/traces", owner).param("status", "abnormal"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(2));
    }

    @Test void everyIllegalEnumAndBoundReturns400WithoutEchoingInput() throws Exception {
        var mvc = mvc();
        for (var invalid : List.of(Map.entry("status", "SUCCEEDED,FAILED"), Map.entry("status", "private-prompt"),
                Map.entry("routerTier", "expensive"), Map.entry("taskType", "private-prompt"),
                Map.entry("failureCategory", "private-prompt"), Map.entry("spanKind", "execute"),
                Map.entry("minDurationMs", "-1"), Map.entry("minDurationMs", "86400001"), Map.entry("minDurationMs", "1.5"),
                Map.entry("minDurationMs", "9223372036854775808"), Map.entry("limit", "0"), Map.entry("limit", "201"),
                Map.entry("limit", "abc"), Map.entry("offset", "-1"), Map.entry("offset", "2147483648"), Map.entry("typo", "x"))) {
            var result = mvc.perform(authenticated("/traces/query", owner).param(invalid.getKey(), invalid.getValue()))
                    .andExpect(status().isBadRequest()).andReturn().getResponse();
            assertThat(Objects.toString(result.getErrorMessage(), "") + result.getContentAsString()).doesNotContain("private-prompt");
        }
        mvc.perform(authenticated("/traces/query", owner).param("limit", "200").param("minDurationMs", "86400000"))
                .andExpect(status().isOk());
        mvc.perform(authenticated("/analytics/export", owner).param("format", "html")).andExpect(status().isBadRequest());
    }

    @Test void authenticationAndForgedOwnerParametersFailClosed() throws Exception {
        add(owner, "FAILED", "pro", "work", "timeout", 100, null, null, "pii_guard");
        var mvc = mvc();
        for (String endpoint : List.of("/traces/query", "/analytics", "/analytics/export")) {
            mvc.perform(get("/api/ai/governance" + endpoint).contextPath("/api")).andExpect(status().isUnauthorized());
            mvc.perform(get("/api/ai/governance" + endpoint).contextPath("/api").header("X-Internal-Token", "invalid")
                    .header("X-User-Id", owner).header("X-User-Role", "user")).andExpect(status().isUnauthorized());
            for (String selector : List.of("owner", "ownerId", "userId"))
                mvc.perform(authenticated(endpoint, other).param(selector, owner)).andExpect(status().isForbidden());
        }
        mvc.perform(authenticated("/traces/query", other)).andExpect(status().isOk()).andExpect(jsonPath("$.totalMatched").value(0));
        var otherAnalytics = json.readTree(mvc.perform(authenticated("/analytics", other)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        for (JsonNode row : otherAnalytics.path("byRouterTier")) assertThat(row.path("count").asInt()).isZero();
        assertThatThrownBy(UserContext::current).isInstanceOf(IllegalStateException.class);
    }

    @Test void tokenlessDevelopmentModeCannotGrantAnonymousAdminToNewRoutes() throws Exception {
        var mvc = mvc("");
        for (String endpoint : List.of("/traces/query", "/analytics", "/analytics/export", "/traces;ignored/query", "/analytics;ignored/export"))
            mvc.perform(get("/api/ai/governance" + endpoint).contextPath("/api")).andExpect(status().isUnauthorized());
        // URI overload preserves % encoding instead of encoding the percent sign twice.
        for (String endpoint : List.of("/traces/%71uery", "/%61nalytics", "/%61nalytics/export"))
            mvc.perform(get(java.net.URI.create("/api/ai/governance" + endpoint)).contextPath("/api")).andExpect(status().isUnauthorized());
    }

    @Test void exactLinearPercentilesTtftRouterAndSuccessDenominators() throws Exception {
        add(owner, "SUCCEEDED", "flash", "chat", null, 100, 10L, 10.0);
        add(owner, "SUCCEEDED", "flash", "chat", null, 200, 30L, 20.0);
        add(owner, "FAILED", "flash", "chat", "timeout", 300, 50L, 30.0);
        add(owner, "CANCELLED", "flash", "chat", "cancelled", 1000, 90L, 40.0);
        add(owner, "RUNNING", "flash", "chat", null, 9000, null, null);
        var node = analytics(); var tier = bucket(node, "byRouterTier", "routerTier", "flash");
        assertThat(tier.path("count").asInt()).isEqualTo(5); assertThat(tier.path("successRate").asDouble()).isEqualTo(0.4);
        assertThat(tier.path("p50DurationMs").asLong()).isEqualTo(250); assertThat(tier.path("p95DurationMs").asLong()).isEqualTo(895);
        assertThat(tier.path("p50TtftMs").asLong()).isEqualTo(40); assertThat(tier.path("avgRouterDurationMs").asDouble()).isEqualTo(25);
        assertThat(bucket(node, "byTaskType", "taskType", "chat").path("p50DurationMs").asLong()).isEqualTo(250);
        assertThat(bucket(node, "byRouterTier", "routerTier", "pro").path("p50DurationMs").isNull()).isTrue();
    }

    @Test void failureFrequencyAndSpanStatisticsCountOnlyActualObservedSpans() throws Exception {
        add(owner, "FAILED", "flash", "chat", "timeout", 100, null, null, "rag", "verify");
        add(owner, "FAILED", "flash", "chat", "timeout", 200, null, null, "rag");
        add(owner, "FAILED", "pro", "work", "tool_error", 300, null, null, "tool");
        add(owner, "SUCCEEDED", "pro", "work", null, 400, null, null, "rag", "visual_check");
        var node = analytics();
        assertThat(node.path("failureBreakdown").get(0).path("failureCategory").asText()).isEqualTo("timeout");
        assertThat(node.path("failureBreakdown").get(0).path("count").asInt()).isEqualTo(2);
        var rag = bucket(node, "spanKindStats", "spanKind", "rag");
        assertThat(rag.path("count").asInt()).isEqualTo(3); assertThat(rag.path("failedCount").asInt()).isEqualTo(2);
        assertThat(rag.path("avgDurationMs").asDouble()).isEqualTo(10);
        assertThat(bucket(node, "spanKindStats", "spanKind", "llm").path("avgDurationMs").asDouble()).isEqualTo(250);
    }

    @Test void dagSweepLineMeasuresNestedTripleAndTouchingIntervalsWithoutInventingSavings() throws Exception {
        // Sum 300, union 200 -> mean concurrency 1.5 and observed saving 100.
        traces().replaceTaskTrace(owner, UUID.randomUUID().toString(), "SUCCEEDED", "work", List.of(
                dag("llm", "dag_planner", 0, 100), dag("rag", "dag_researcher", 50, 100), dag("llm", "dag_analyst", 100, 100)));
        // Sum 400, union 200 -> 2.0 and 200 (three simultaneous intervals).
        traces().replaceTaskTrace(owner, UUID.randomUUID().toString(), "SUCCEEDED", "work", List.of(
                dag("llm", "dag_planner", 0, 200), dag("rag", "dag_researcher", 50, 100), dag("llm", "dag_analyst", 50, 100)));
        // Touching endpoints, zero duration and an idle gap do not create overlap or savings.
        traces().replaceTaskTrace(owner, UUID.randomUUID().toString(), "SUCCEEDED", "work", List.of(
                dag("llm", "dag_planner", 0, 100), dag("rag", "dag_researcher", 100, 100), dag("llm", "dag_analyst", 300, 0)));
        // Generic nested model/tool instrumentation is not evidence of a Work DAG.
        traces().replaceTaskTrace(owner, UUID.randomUUID().toString(), "SUCCEEDED", "coding", List.of(
                dag("llm", "generation", 0, 500), dag("tool", "tool_call", 100, 100)));
        var dag = analytics().path("dagSummary");
        assertThat(dag.path("dagTaskCount").asInt()).isEqualTo(2);
        assertThat(dag.path("candidateDagTaskCount").asInt()).isEqualTo(3);
        assertThat(dag.path("avgConcurrency").asDouble()).isEqualTo(1.75);
        assertThat(dag.path("avgSavedDurationMs").asDouble()).isEqualTo(150);
        assertThat(dag.path("observationalEstimate").asBoolean()).isTrue();
        assertThat(dag.path("method").asText()).isNotBlank();
    }

    @Test void csvFormulaPrefixesAreNeutralizedAndQuotesAreEscaped() {
        for (String input : List.of("=1+1", "+SUM(A1)", "-1+2", "@SUM(A1)", "\t=SUM(A1)", "\r=SUM(A1)"))
            assertThat(GovernanceAnalyticsService.csvCell(input)).isEqualTo("\"'" + input + "\"");
        assertThat(GovernanceAnalyticsService.csvCell("a,\"b\"\nnext")).isEqualTo("\"a,\"\"b\"\"\nnext\"");
        assertThat(GovernanceAnalyticsService.csvCell("flash")).isEqualTo("\"flash\"");
    }

    @Test void spanDurationTotalsExcludeRunningMeasurementsAndKeepActualCounts() throws Exception {
        add(owner, "SUCCEEDED", "local", "chat", null, 100, null, null, "rag");
        add(owner, "RUNNING", "local", "chat", null, 5000, null, null, "rag");
        var node = analytics(); var rag = bucket(node, "spanKindStats", "spanKind", "rag");
        assertThat(rag.path("count").asInt()).isEqualTo(2);
        assertThat(rag.path("durationSampleCount").asInt()).isEqualTo(1);
        assertThat(rag.path("totalDurationMs").asLong()).isEqualTo(10);
        assertThat(rag.path("avgDurationMs").asDouble()).isEqualTo(10);
        assertThat(bucket(node, "spanKindStats", "spanKind", "llm").path("totalDurationMs").asLong()).isEqualTo(100);
    }

    @Test void jsonFingerprintCoversAllPayloadFieldsAndExportIsDeterministicAndContentFree() throws Exception {
        add(owner, "FAILED", "flash", "chat", "timeout", 100, 20L, 10.0, "pii_guard");
        var mvc = mvc();
        var response = mvc.perform(authenticated("/analytics/export", owner).param("format", "json"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("Content-Disposition", "attachment; filename=\"analytics-v1.json\""))
                .andReturn().getResponse();
        ObjectNode export = (ObjectNode) json.readTree(response.getContentAsString());
        assertThat(export.path("schemaVersion").asText()).isEqualTo("analytics-v1");
        String fingerprint = export.remove("fingerprintSha256").asText();
        // Independent recursive key-sort canonicalization, not the production fingerprint helper.
        byte[] canonical = json.writeValueAsBytes(sorted(export));
        assertThat(fingerprint).matches("[a-f0-9]{64}").isEqualTo(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical)));
        try (var ignored = UserContext.open(user)) {
            assertThat(json.readTree(service().exportJsonCurrent())).isEqualTo(json.readTree(response.getContentAsString()));
        }
        String body = response.getContentAsString();
        assertThat(body).doesNotContain(owner, other, "ownerId", "prompt", "apiKey", "completion");
        export.put("tampered", true);
        assertThat(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(sorted(export))))).isNotEqualTo(fingerprint);
        var csv = mvc.perform(authenticated("/analytics/export", owner).param("format", "csv"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("Content-Disposition", "attachment; filename=\"analytics-v1.csv\""))
                .andReturn().getResponse();
        assertThat(csv.getContentAsString()).contains("flash", "timeout", "pii_guard").doesNotContain(owner, "prompt", "apiKey");
        if (Boolean.getBoolean("wave8.exportBrowserFixture")) {
            // Optional local cross-language contract artifact; synthetic aggregates only.
            Files.write(Path.of("target", "analytics-java-fixture.json"), response.getContentAsByteArray());
            Files.write(Path.of("target", "analytics-java-fixture.csv"), csv.getContentAsByteArray());
        }
    }
    private Object sorted(JsonNode node) {
        if (node.isObject()) {
            var result = new TreeMap<String,Object>(); node.fields().forEachRemaining(e -> result.put(e.getKey(), sorted(e.getValue()))); return result;
        }
        if (node.isArray()) { var result = new ArrayList<>(); node.forEach(e -> result.add(sorted(e))); return result; }
        return json.convertValue(node, Object.class);
    }

    @Test void emptyAndOldTraceRecordsRemainUsableWithoutFabricatedMeasurements() throws Exception {
        var empty = analytics();
        assertThat(empty.path("dagSummary").path("dagTaskCount").asInt()).isZero();
        assertThat(empty.path("dagSummary").path("avgConcurrency").asDouble()).isZero();
        for (JsonNode tier : empty.path("byRouterTier")) {
            assertThat(tier.path("count").asInt()).isZero(); assertThat(tier.path("p50TtftMs").isNull()).isTrue();
        }
        Path file = dir.resolve(owner).resolve("traces.jsonl"); Files.createDirectories(file.getParent());
        Files.writeString(file, json.writeValueAsString(Map.of("traceId", UUID.randomUUID().toString(), "ownerId", owner,
                "taskType", "chat", "status", "SUCCEEDED", "startedAt", clock.millis(), "durationMs", 100)) + "\n");
        var old = analytics(); var unknown = bucket(old, "byRouterTier", "routerTier", "unknown");
        assertThat(unknown.path("count").asInt()).isEqualTo(1); assertThat(unknown.path("p50DurationMs").asInt()).isEqualTo(100);
        assertThat(unknown.path("p50TtftMs").isNull()).isTrue(); assertThat(unknown.path("avgRouterDurationMs").isNull()).isTrue();
        for (JsonNode span : old.path("spanKindStats")) assertThat(span.path("count").asInt()).isZero();
        assertThat(response(mvc(), "/traces/query").path("totalMatched").asInt()).isEqualTo(1);
    }

    @Test void ledgerFallbackUsesAuthenticatedIdentityAndDeduplicatesExistingTrace() throws Exception {
        try (var ignored = UserContext.open(user)) {
            var lease = ledger().reserve("test", "fixture", 100); ledger().finish(lease, 3L, 2L, "SUCCEEDED");
        }
        var fallback = bucket(analytics(), "byRouterTier", "routerTier", "unknown");
        assertThat(fallback.path("count").asInt()).isEqualTo(1);
        try (var ignored = UserContext.open(user)) {
            traces().completeTrace(owner, ledger().events().getFirst(), "chat", "flash", null);
        }
        var merged = analytics();
        assertThat(bucket(merged, "byRouterTier", "routerTier", "flash").path("count").asInt()).isEqualTo(1);
        assertThat(bucket(merged, "byRouterTier", "routerTier", "unknown").path("count").asInt()).isZero();
        var otherNode = json.readTree(mvc().perform(authenticated("/analytics", other)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        for (JsonNode tier : otherNode.path("byRouterTier")) assertThat(tier.path("count").asInt()).isZero();
    }

    @Test void storageTamperingIsResanitizedAndCorruptStorageFailsClosed() throws Exception {
        add(owner, "FAILED", "flash", "chat", "timeout", 100, null, null, "rag");
        Path file = dir.resolve(owner).resolve("traces.jsonl");
        String secret = "SYNTHETIC_PRIVATE_PROMPT_sk-private-key_email@example.test";
        String disk = Files.readString(file);
        Files.writeString(file, disk.replace("\"flash\"", json.writeValueAsString(secret)).replace("\"chat\"", json.writeValueAsString(secret)));
        assertThat(response(mvc(), "/traces/query").toString()).doesNotContain(secret);
        assertThat(response(mvc(), "/analytics/export").toString()).doesNotContain(secret);
        Files.writeString(file, json.writeValueAsString(Map.of("prompt", secret)) + "\n");
        for (String path : List.of("/traces/query", "/analytics", "/analytics/export")) {
            var result = mvc().perform(authenticated(path, owner)).andExpect(status().isServiceUnavailable()).andReturn().getResponse();
            assertThat(result.getContentAsString() + result.getErrorMessage()).doesNotContain(secret);
        }
    }
}
