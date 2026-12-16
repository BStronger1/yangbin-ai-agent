package com.yangbin.yangbinaiagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.controller.GovernanceController;
import com.yangbin.yangbinaiagent.controller.RouterController;
import com.yangbin.yangbinaiagent.governance.ModelGovernance;
import com.yangbin.yangbinaiagent.router.*;
import com.yangbin.yangbinaiagent.security.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;

class RouterFeedbackAndGuardrailsTest {
    @TempDir Path dir;
    private final ObjectMapper json = new ObjectMapper();
    private final Clock clock = Clock.fixed(Instant.parse("2026-11-30T12:00:00Z"), ZoneOffset.UTC);
    private final UserContext.User a = new UserContext.User("a".repeat(32), "user");
    private final UserContext.User b = new UserContext.User("b".repeat(32), "user");
    private RouterFeedbackStore store() { return new RouterFeedbackStore(json, dir, clock); }
    private RouterFeedbackStore.FeedbackEntry add(RouterFeedbackStore store, String owner) {
        return store.record(owner, "c".repeat(32), UUID.randomUUID().toString(), "local", "flash", "general_chat_qa", "balanced", "user_escalate_retry");
    }
    @Test void feedbackIsOwnerScopedBoundedAndDurableWithoutRawText() throws Exception {
        var store = store();
        for (int i = 0; i < 505; i++) add(store, a.id());
        assertThat(store.recent(a.id())).hasSize(500);
        assertThat(store.recent(b.id())).isEmpty();
        assertThat(store.summary(a.id())).containsEntry("escalationFeedbackCount", 500)
                .containsEntry("escalationByTier", Map.of("local", 500L));
        assertThat(store().recent(a.id())).hasSize(500);
        var rows = Files.readAllLines(dir.resolve(a.id()).resolve("router-feedback.jsonl"));
        assertThat(rows).hasSize(500);
        var fields = json.readTree(rows.getFirst());
        assertThat(fields.size()).isEqualTo(9);
        assertThat(fields.has("text")).isFalse();
        assertThatThrownBy(() -> store.record(a.id(), null, null, "local", "flash", "secret text", "balanced", "other"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageNotContaining("secret text");
    }
    @Test void feedbackRejectsUnsafeMetadataAndCorruption() throws Exception {
        var store = store();
        assertThatThrownBy(() -> add(store, "../outside")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.record(a.id(), "sk-private-value", null, "local", "pro", "unknown", "balanced", "other")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.record(a.id(), null, "raw prompt", "local", "pro", "unknown", "balanced", "other")).isInstanceOf(IllegalArgumentException.class);
        for (String[] values : List.of(new String[]{"bad", "pro", "unknown", "quality", "other"},
                new String[]{"local", "pro", "unknown", "bad", "other"}, new String[]{"local", "pro", "unknown", "quality", "raw text"})) {
            assertThatThrownBy(() -> store.record(a.id(), null, null, values[0], values[1], values[2], values[3], values[4])).isInstanceOf(IllegalArgumentException.class);
        }
        add(store, a.id());
        Files.writeString(dir.resolve(a.id()).resolve("router-feedback.jsonl"), "{\"text\":\"never expose this\"}\n");
        assertThatThrownBy(() -> store.recent(a.id())).isInstanceOf(IllegalStateException.class).hasNoCause().hasMessageNotContaining("never expose");
    }
    @Test void concurrentFeedbackDoesNotLoseWrites() throws Exception {
        var store = store();
        try (var pool = Executors.newFixedThreadPool(8)) {
            var futures = new ArrayList<Future<?>>();
            for (int i = 0; i < 48; i++) futures.add(pool.submit(() -> add(store, a.id())));
            for (var future : futures) future.get(20, TimeUnit.SECONDS);
        }
        assertThat(store.recent(a.id())).hasSize(48);
        assertThat(store.recent(a.id()).stream().map(RouterFeedbackStore.FeedbackEntry::id).distinct()).hasSize(48);
    }
    @Test void feedbackRejectsSymbolicLinksIncludingAncestors() throws Exception {
        Path outside = Files.createDirectory(dir.resolve("outside")), link = dir.resolve("link");
        try { Files.createSymbolicLink(link, outside); }
        catch (UnsupportedOperationException | java.nio.file.FileSystemException unavailable) {
            // Windows may lack symlink privilege; exercise the same NOFOLLOW special-path guard with a regular file.
            Files.writeString(link, "not a directory");
            assertThatThrownBy(() -> add(new RouterFeedbackStore(json, link.resolve("child"), clock), a.id())).isInstanceOf(IllegalStateException.class);
            return;
        }
        assertThatThrownBy(() -> new RouterFeedbackStore(json, link.resolve("child"), clock)).isInstanceOf(IllegalStateException.class);
        var store = store(); Files.createSymbolicLink(dir.resolve(a.id()), outside);
        assertThatThrownBy(() -> add(store, a.id())).isInstanceOf(IllegalStateException.class);
        Files.delete(dir.resolve(a.id())); Files.createDirectory(dir.resolve(a.id()));
        Path target = Files.writeString(outside.resolve("feedback.jsonl"), "");
        Files.createSymbolicLink(dir.resolve(a.id()).resolve("router-feedback.jsonl"), target);
        assertThatThrownBy(() -> add(store, a.id())).isInstanceOf(IllegalStateException.class);
        assertThat(Files.readString(target)).isEmpty();
    }
    @Test void controllersAndTelemetryRemainOwnerScopedAndIgnoreExtraText() throws Exception {
        var store = store(); var router = new SmartRouterService(new RouterProperties(), null, null);
        router.setFeedbackStore(store); var controller = new RouterController(router); controller.setFeedbackStore(store);
        var request = json.copy().disable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .readValue("{\"originalTier\":\"local\",\"requestedTier\":\"pro\",\"intent\":\"unknown\",\"budgetMode\":\"quality\",\"reason\":\"other\",\"text\":\"sk-private-not-for-storage\"}", RouterController.FeedbackRequest.class);
        try (var scope = UserContext.open(a)) {
            assertThat(controller.feedback(request)).containsEntry("status", "recorded").containsEntry("escalationFeedbackCount", 1);
            assertThat(controller.status()).containsEntry("escalationFeedbackCount", 1);
            assertThat((List<?>)controller.feedback().get("entries")).hasSize(1);
        }
        try (var scope = UserContext.open(b)) { assertThat(controller.status()).containsEntry("escalationFeedbackCount", 0); }
        assertThat(Files.readString(dir.resolve(a.id()).resolve("router-feedback.jsonl"))).doesNotContain("sk-private", "text");
    }
    @Test void scannerDetectsAllSecretFamiliesAndNeverLeaksFindingSamples() throws Exception {
        var guard = new PiiGuardService(); guard.setMode("redact");
        var samples = List.of("sk-proj-" + "a".repeat(24), "sk-ant-" + "b".repeat(24), "ghp_" + "c".repeat(36),
                "AKIA" + "A".repeat(16), "AIza" + "d".repeat(35), "Bearer synthetic.token.value",
                "-----BEGIN RSA PRIVATE KEY-----\nSYNTHETIC-ONLY\n-----END RSA PRIVATE KEY-----", "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.syntheticSignature");
        for (String sample : samples) {
            var result = guard.scan("prefix " + sample + " suffix");
            assertThat(result.hasSecrets()).as(sample.substring(0, 4)).isTrue();
            assertThat(result.sanitizedText()).isEqualTo("prefix [REDACTED] suffix");
            assertThat(json.writeValueAsString(result.findings())).doesNotContain(sample);
        }
    }
    @Test void scannerChecksResidentChecksumLuhnMobileBoundariesAndEmail() throws Exception {
        var guard = new PiiGuardService(); guard.setMode("redact");
        for (String value : List.of("13800138000", "11010519491231002X", "4111111111111111", "4000000000000000006", "fixture@example.test")) {
            var result = guard.scan(value); assertThat(result.hasPii()).isTrue();
            assertThat(result.sanitizedText()).isEqualTo("[REDACTED]");
            assertThat(json.writeValueAsString(result.findings())).doesNotContain(value);
        }
        for (String value : List.of("110105194912310021", "4111111111111112", "0000000000000000", "0138001380009"))
            assertThat(guard.scan(value).detected()).as(value).isFalse();
    }
    @Test void scannerModesAndEndpointLimits() {
        var guard = new PiiGuardService(); String text = "fixture@example.test";
        assertThat(guard.scan(text).mode()).isEqualTo("audit");
        assertThat(guard.scan(text).detected()).isTrue(); assertThat(guard.scan(text).sanitizedText()).isEqualTo(text);
        guard.setMode("off"); assertThat(guard.scan(text).detected()).isFalse();
        assertThatThrownBy(() -> guard.setMode("invalid")).isInstanceOf(IllegalArgumentException.class);
        var controller = new GovernanceController(null); controller.setPiiGuard(guard);
        try (var scope = UserContext.open(a)) {
            assertThat(controller.piiScan(new GovernanceController.PiiScanRequest("x".repeat(24000))).sanitizedText()).hasSize(24000);
            assertThatThrownBy(() -> controller.piiScan(new GovernanceController.PiiScanRequest("x".repeat(24001)))).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
            assertThatThrownBy(() -> guard.scan(null)).isInstanceOf(IllegalArgumentException.class);
        }
    }
    @Test void newHttpEndpointsRejectInvalidPayloadsWith400() throws Exception {
        var router = new RouterController(new SmartRouterService(new RouterProperties(), null, null)); router.setFeedbackStore(store());
        var governance = new GovernanceController(null); governance.setPiiGuard(new PiiGuardService());
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(router, governance).build();
        try (var scope = UserContext.open(a)) {
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/ai/router/feedback")
                    .contentType("application/json").content("{\"originalTier\":\"raw secret text\"}"))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isBadRequest());
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/ai/governance/pii-scan")
                    .contentType("application/json").content(json.writeValueAsString(Map.of("text", "x".repeat(24001)))))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isBadRequest());
            assertThat(store().recent(a.id())).isEmpty();
        }
    }
    private ModelGovernance governance() { return new ModelGovernance(json, dir, clock, new ModelGovernance.Limits(2, 8, 100, 100_000_000, 128)); }
    @Test void usdCircuitBreakerBlocksAtCapAndPersistsAcrossRestart() {
        var governance = governance(); governance.setDailyUsdCap(1.0);
        try (var scope = UserContext.open(a)) {
            var lease = governance.reserve("deepseek", "deepseek-v4-pro-0813", 100);
            governance.finish(lease, 1_000_000L, 0L, "SUCCEEDED");
            assertThat(governance.estimatedUsdSpent()).isEqualTo(1.32);
            assertThatThrownBy(() -> governance.reserve("deepseek", "deepseek-v4-pro", 100))
                    .isInstanceOf(ModelGovernance.Denied.class).hasMessage("今日估算及在途预扣费用将超出上限，已触发成本熔断");
            var restarted = governance(); restarted.setDailyUsdCap(1.0);
            assertThatThrownBy(() -> restarted.reserve("deepseek", "deepseek-v4-pro", 100)).isInstanceOf(ModelGovernance.Denied.class);
            governance.setDailyUsdCap(0); assertThat(governance.reserve("deepseek", "deepseek-v4-pro", 100)).isNotNull();
        }
        governance.setDailyUsdCap(1.0);
        assertThat(UserContext.call(b, () -> governance.reserve("deepseek", "deepseek-v4-pro", 100))).isNotNull();
    }
    @Test void costEstimatesKeepUnknownModelsAndUsageUnknown() {
        assertThat(ModelGovernance.estimateCostUsd("deepseek-v4.1-flash-1017", 1_000_000L, 1_000_000L)).isEqualTo(1.50);
        assertThat(ModelGovernance.estimateCostUsd("deepseek-v4-pro", 1_000_000L, 1_000_000L)).isEqualTo(5.28);
        assertThat(ModelGovernance.estimateCostUsd("Qwen/Qwen3-4B", 100L, 100L)).isZero();
        assertThat(ModelGovernance.estimateCostUsd("custom", 100L, 100L)).isNull();
        assertThat(ModelGovernance.estimateCostUsd("deepseek-v4-pro-future", 100L, 100L)).isNull();
        assertThat(ModelGovernance.estimateCostUsd("deepseek-v4-pro", null, 100L)).isNull();
        assertThat(ModelGovernance.estimateCostUsd("deepseek-v4-pro", -1L, 100L)).isNull();
        assertThatThrownBy(() -> governance().setDailyUsdCap(Double.NaN)).isInstanceOf(IllegalArgumentException.class);
    }
}
