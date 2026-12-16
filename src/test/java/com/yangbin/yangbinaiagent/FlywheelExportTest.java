package com.yangbin.yangbinaiagent;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.config.InternalApiTokenFilter;
import com.yangbin.yangbinaiagent.controller.GovernanceController;
import com.yangbin.yangbinaiagent.governance.*;
import com.yangbin.yangbinaiagent.router.RouterFeedbackStore;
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
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class FlywheelExportTest {
    @TempDir Path dir;
    private final ObjectMapper json = new ObjectMapper();
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-04T00:00:00Z"), ZoneOffset.UTC);
    private final String owner = "a".repeat(32), other = "b".repeat(32), request = "c".repeat(32);
    private final UserContext.User user = new UserContext.User(owner, "user");
    private final String token = "synthetic-local-filter-token";
    private int eventSequence, feedbackSequence;
    private RouterFeedbackStore feedback() { return new RouterFeedbackStore(json, dir, clock); }
    private TaskTraceStore traces() { return new TaskTraceStore(json, dir, clock); }
    private FlywheelExportService service() { return new FlywheelExportService(feedback(), traces(), json, clock); }
    private ModelGovernance governance() { return new ModelGovernance(json, dir, clock, new ModelGovernance.Limits(2, 8, 100, 100_000_000, 128)); }
    private ModelGovernance.Event event(String req, String status) {
        String traceId = UUID.nameUUIDFromBytes(("flywheel-fixture-" + (++eventSequence) + ":" + req + ":" + status).getBytes(StandardCharsets.UTF_8)).toString();
        return new ModelGovernance.Event(traceId, req, "test", "fixture", status,
                clock.millis(), 100, 100, 3L, 2L, 5, "UNKNOWN", 10L, 5.0, null);
    }
    private void add(String req, String trace, String from, String to, String intent) {
        new RouterFeedbackStore(json, dir, Clock.offset(clock, Duration.ofMillis(-1000 + (++feedbackSequence))))
                .record(owner, req, trace, from, to, intent, "balanced", "user_escalate_retry");
    }
    private void fixture() {
        var traceStore = traces();
        traceStore.recordSpan(owner, request, "router", "routing", "SUCCEEDED", 2,
                Map.of("intent", "coding_debug_repair", "tier", "flash"));
        var text = traceStore.completeTrace(owner, event(request, "FAILED"), "coding_debug_repair", "flash", "model_error");
        add(request, text.traceId(), "flash", "pro", "coding_debug_repair");
        add(request, text.traceId(), "flash", "pro", "coding_debug_repair");
        add("d".repeat(32), null, "flash", "local", "coding_debug_repair");
        add("e".repeat(32), null, "flash", "flash", "coding_debug_repair");
        var mm = traceStore.completeTrace(owner, event("f".repeat(32), "SUCCEEDED"), "visual_code_debug", "mm_ocr_text", null);
        add("f".repeat(32), mm.traceId(), "mm_ocr_text", "mm_local_vlm", "visual_code_debug");
        add("1".repeat(32), null, "abstain", "pro", "out_of_scope_or_unsafe");
        add("2".repeat(32), null, "local", "pro", "unknown");
        traceStore.completeTrace(owner, event("3".repeat(32), "FAILED"), "chat", "unknown", "timeout");
        traceStore.completeTrace(owner, event("4".repeat(32), "SUCCEEDED"), "general_chat_qa", "local", null);
        feedback().record(other, request, text.traceId(), "local", "flash", "general_chat_qa", "economy", "quality_low");
        traceStore.completeTrace(other, event(request, "FAILED"), "general_chat_qa", "local", "model_error");
    }
    @SuppressWarnings("unchecked") private Map<String,Object> stats(Map<String,Object> bundle) { return (Map<String,Object>) bundle.get("flywheelStats"); }
    @SuppressWarnings("unchecked") private List<Map<String,Object>> rows(Map<String,Object> bundle, String key) { return (List<Map<String,Object>>) bundle.get(key); }

    @Test void exportIsOwnerScopedReadOnlyAndContainsOnlyClosedProjection() throws Exception {
        fixture(); var service = service();
        Path journal = dir.resolve(owner).resolve("router-feedback.jsonl"), traceJournal = dir.resolve(owner).resolve("traces.jsonl");
        byte[] beforeFeedback = Files.readAllBytes(journal), beforeTraces = Files.readAllBytes(traceJournal);
        Map<String,Object> bundle;
        try (var ignored = UserContext.open(user)) { bundle = service.exportCurrent(); }
        assertThat(bundle.keySet()).containsExactlyInAnyOrder("schemaVersion", "redacted", "exportedAt", "feedbackEntries", "failedTraces", "flywheelStats", "fingerprintSha256");
        assertThat(bundle).containsEntry("schemaVersion", "flywheel-v1").containsEntry("redacted", true);
        assertThat(rows(bundle, "feedbackEntries")).hasSize(7);
        assertThat(rows(bundle, "failedTraces")).hasSize(3);
        for (var row : rows(bundle, "feedbackEntries")) {
            assertThat(row.keySet()).containsExactlyInAnyOrder("recordedAt", "requestId", "traceId", "originalTier", "requestedTier", "intent", "budgetMode");
            assertThat((String) row.get("requestId")).matches("[a-f0-9]{64}");
        }
        for (var row : rows(bundle, "failedTraces")) assertThat(row.keySet()).containsExactlyInAnyOrder("traceId", "requestId", "status", "intent",
                "originalTier", "requestedTier", "stepCount", "failedStepCount", "escalationCount");
        String serialized = json.writeValueAsString(bundle);
        assertThat(serialized).doesNotContain(owner, other, request, "ownerId", "prompt", "content", "apiKey", "provider", "model", "spans");
        assertThat(Files.readAllBytes(journal)).isEqualTo(beforeFeedback);
        assertThat(Files.readAllBytes(traceJournal)).isEqualTo(beforeTraces);
        assertThat(rows(service.exportBundle(other), "feedbackEntries")).hasSize(1);
        assertThat(rows(service.exportBundle(other), "feedbackEntries").getFirst().get("requestId"))
                .isNotEqualTo(rows(bundle, "feedbackEntries").getFirst().get("requestId"));
        assertThatThrownBy(service::exportCurrent).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> service.exportBundle("../other")).isInstanceOf(IllegalArgumentException.class);
        // Public CI can produce the browser fixture without the private research checkout.
        Path exported = Path.of(System.getProperty("flywheel.fixture.path", "target/flywheel-java-fixture.json"));
        Files.createDirectories(exported.toAbsolutePath().getParent());
        Files.writeString(exported, serialized, StandardCharsets.UTF_8);
    }

    @Test void aggregatesUseDeduplicatedRetainedFeedbackDenominatorsAndIgnoreUnsafeTransitions() {
        fixture(); var bundle = service().exportBundle(owner); var stats = stats(bundle);
        assertThat(stats).containsEntry("retainedFeedbackCount", 7).containsEntry("totalEscalationFeedback", 2)
                .containsEntry("duplicateFeedbackCount", 1).containsEntry("invalidTransitionCount", 4)
                .containsEntry("failedTraceCount", 2).containsEntry("escalatedTraceCount", 2).containsEntry("traceCount", 4)
                .containsEntry("denominator", "retained_feedback_entries").containsEntry("retention", Map.of("feedbackLimit", 500, "traceLimit", 200));
        var textBucket = rows(stats, "escalationRateByTier").stream().filter(r -> r.get("intent").equals("coding_debug_repair")).findFirst().orElseThrow();
        assertThat(textBucket).containsEntry("feedbackCount", 3).containsEntry("escalationCount", 1).containsEntry("escalationRate", 1.0 / 3);
        assertThat(rows(stats, "escalationHotspots")).containsExactly(
                Map.of("intent", "coding_debug_repair", "originalTier", "flash", "requestedTier", "pro", "count", 1),
                Map.of("intent", "visual_code_debug", "originalTier", "mm_ocr_text", "requestedTier", "mm_local_vlm", "count", 1));
    }

    @Test void anonymousFeedbackRemainsDistinctAndCrossModalityAbstainOrUnknownNeverBecomesUpgrade() {
        add(null, null, "flash", "pro", "general_chat_qa"); add(null, null, "flash", "pro", "general_chat_qa");
        add(request, null, "flash", "mm_cloud_vlm", "general_chat_qa");
        add(request, null, "abstain", "pro", "general_chat_qa");
        add(request, null, "mm_ocr_text", "mm_cloud_vlm", "general_chat_qa");
        add(request, null, "local", "pro", "visual_code_debug");
        var bundle = service().exportBundle(owner);
        assertThat(stats(bundle)).containsEntry("totalEscalationFeedback", 2).containsEntry("duplicateFeedbackCount", 0).containsEntry("invalidTransitionCount", 4);
        assertThat(rows(bundle, "feedbackEntries").stream().map(r -> r.get("requestId")).distinct().count()).isEqualTo(3);
    }

    @Test void explicitTraceIdsDoNotAttachFeedbackToEveryCallSharingRequestId() {
        var store = traces();
        var first = store.completeTrace(owner, event(request, "SUCCEEDED"), "general_chat_qa", "flash", null);
        store.completeTrace(owner, event(request, "SUCCEEDED"), "general_chat_qa", "flash", null);
        add(request, first.traceId(), "flash", "pro", "general_chat_qa");
        var bundle = service().exportBundle(owner);
        assertThat(rows(bundle, "failedTraces")).hasSize(1);
        assertThat(stats(bundle)).containsEntry("escalatedTraceCount", 1).containsEntry("traceCount", 2);
    }

    @Test void diskTamperingCannotReintroduceRawContentAndCorruptFeedbackFailsClosed() throws Exception {
        String secret = "SYNTHETIC_PRIVATE_PROMPT_api_key_email@example.test";
        var store = traces();
        store.recordSpan(owner, request, "tool", secret, "FAILED", 1, Map.of("prompt", secret, "apiKey", secret));
        store.completeTrace(owner, event(request, "FAILED"), secret, secret, secret);
        Path traceFile = dir.resolve(owner).resolve("traces.jsonl");
        String disk = Files.readString(traceFile);
        Files.writeString(traceFile, disk.replace("\"custom\"", json.writeValueAsString(secret)).replace("\"model_call\"", json.writeValueAsString(secret)));
        assertThat(json.writeValueAsString(service().exportBundle(owner))).doesNotContain(secret, "apiKey", "prompt", "email@");
        add(request, null, "local", "pro", "general_chat_qa");
        Path feedbackFile = dir.resolve(owner).resolve("router-feedback.jsonl");
        String feedbackDisk = Files.readString(feedbackFile);
        Files.writeString(feedbackFile, feedbackDisk.replaceFirst("\\{", "{\"prompt\":\"SYNTHETIC_PRIVATE\","));
        assertThatThrownBy(() -> service().exportBundle(owner)).isInstanceOf(IllegalStateException.class).hasMessageNotContaining("SYNTHETIC_PRIVATE");
    }

    @Test void fingerprintCoversEveryFieldAndRemainsStableAcrossReloadAndKeyOrder() throws Exception {
        fixture(); var service = service(); var bundle = service.exportBundle(owner);
        assertThat((String) bundle.get("fingerprintSha256")).matches("[a-f0-9]{64}").isEqualTo(service.fingerprint(bundle));
        assertThat(service().exportBundle(owner)).isEqualTo(bundle);
        var reversed = new LinkedHashMap<String,Object>();
        var keys = new ArrayList<>(bundle.keySet()); Collections.reverse(keys); keys.forEach(key -> reversed.put(key, bundle.get(key)));
        assertThat(service.fingerprint(reversed)).isEqualTo(bundle.get("fingerprintSha256"));
        reversed.put("redacted", false); assertThat(service.fingerprint(reversed)).isNotEqualTo(bundle.get("fingerprintSha256"));
        var altered = json.readValue(json.writeValueAsString(bundle), new TypeReference<Map<String,Object>>() {});
        stats(altered).put("totalEscalationFeedback", 999);
        assertThat(service.fingerprint(altered)).isNotEqualTo(bundle.get("fingerprintSha256"));
    }

    private MockMvc mvc() {
        var controller = new GovernanceController(governance()); controller.setFlywheel(service()); controller.setTraceStore(traces());
        return MockMvcBuilders.standaloneSetup(controller).addFilters(new InternalApiTokenFilter(token)).build();
    }
    private MockHttpServletRequestBuilder authenticated(String path, String account) {
        return get("/api/ai/governance" + path).contextPath("/api").header("X-Internal-Token", token)
                .header("X-User-Id", account).header("X-User-Role", "user");
    }

    @Test void realAuthenticationFilterAndControllerEnforce401And403AccountBoundaries() throws Exception {
        fixture(); var mvc = mvc();
        mvc.perform(get("/api/ai/governance/flywheel/export").contextPath("/api")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/ai/governance/flywheel/export").contextPath("/api").header("X-Internal-Token", "invalid")
                .header("X-User-Id", owner).header("X-User-Role", "user")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/ai/governance/flywheel/export").contextPath("/api").header("X-Internal-Token", token)
                .header("X-User-Id", owner).header("X-User-Role", "admin")).andExpect(status().isUnauthorized());
        for (String selector : List.of("owner", "ownerId", "userId")) {
            mvc.perform(authenticated("/flywheel/export", other).param(selector, owner)).andExpect(status().isForbidden());
            mvc.perform(authenticated("/flywheel/stats", owner).param(selector, owner)).andExpect(status().isForbidden());
        }
        mvc.perform(authenticated("/flywheel/export", owner)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store")).andExpect(header().string("Content-Disposition", "attachment; filename=\"flywheel-v1.json\""))
                .andExpect(jsonPath("$.flywheelStats.totalEscalationFeedback").value(2));
        mvc.perform(authenticated("/flywheel/export", other)).andExpect(status().isOk())
                .andExpect(jsonPath("$.feedbackEntries.length()").value(1)).andExpect(jsonPath("$.flywheelStats.totalEscalationFeedback").value(1));
        assertThatThrownBy(UserContext::current).isInstanceOf(IllegalStateException.class);
    }

    @Test void summaryRetainsAllLegacyFieldsAndAddsReadonlyStatsAlias() throws Exception {
        fixture(); var mvc = mvc();
        Set<String> legacyFields = new HashSet<>();
        try (var ignored = UserContext.open(user)) { json.valueToTree(governance().summary()).fieldNames().forEachRemaining(legacyFields::add); }
        for (String suffix : List.of("", "/summary")) {
            var response = mvc.perform(authenticated(suffix, owner)).andExpect(status().isOk()).andReturn().getResponse();
            var node = json.readTree(response.getContentAsString()); var fields = new HashSet<String>(); node.fieldNames().forEachRemaining(fields::add);
            assertThat(fields).containsAll(legacyFields); assertThat(fields).hasSize(legacyFields.size() + 1);
            assertThat(node.path("flywheelStats").path("totalEscalationFeedback").asInt()).isEqualTo(2);
        }
        mvc.perform(authenticated("/flywheel/stats", other)).andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.totalEscalationFeedback").value(1));
    }

    @Test void corruptFlywheelJournalsPreserveLegacySummaryButExportsFailClosedWithoutContent() throws Exception {
        fixture(); var gov = governance();
        com.fasterxml.jackson.databind.JsonNode expected;
        try (var ignored = UserContext.open(user)) {
            var lease = gov.reserve("test", "fixture", 100); gov.finish(lease, 3L, 2L, "SUCCEEDED");
            expected = json.readTree(json.writeValueAsString(gov.summary()));
        }
        var mvc = mvc(); String secret = "SYNTHETIC_PRIVATE_PROMPT_email@example.test";
        for (String journal : List.of("router-feedback.jsonl", "traces.jsonl")) {
            Path path = dir.resolve(owner).resolve(journal); byte[] original = Files.readAllBytes(path);
            Files.writeString(path, json.writeValueAsString(Map.of("prompt", secret)) + "\n");
            for (String suffix : List.of("", "/summary")) {
                var response = mvc.perform(authenticated(suffix, owner)).andExpect(status().isOk()).andReturn().getResponse();
                var summary = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(response.getContentAsString());
                assertThat(summary.path("flywheelStats").isNull()).isTrue();
                summary.remove("flywheelStats"); assertThat(summary).isEqualTo(expected);
                assertThat(response.getContentAsString()).doesNotContain(secret, "prompt", "unavailable");
            }
            for (String suffix : List.of("/flywheel/export", "/flywheel/stats")) {
                var response = mvc.perform(authenticated(suffix, owner)).andExpect(status().isServiceUnavailable()).andReturn().getResponse();
                assertThat(response.getContentAsString()).doesNotContain(secret, "feedbackEntries", "failedTraces");
                assertThat(response.getErrorMessage()).isEqualTo("Flywheel unavailable");
            }
            Files.write(path, original);
        }
    }

    @Test void javaExportIsAcceptedByActualOfflinePythonIngestAndHashContract() throws Exception {
        fixture(); Path bundle = dir.resolve("flywheel-java-contract.json");
        Files.writeString(bundle, json.writeValueAsString(service().exportBundle(owner)), StandardCharsets.UTF_8);
        Path scripts = Path.of(System.getProperty("flywheel.scripts.dir", "../../experiments/minimind-router")).normalize().toAbsolutePath();
        assertThat(scripts.resolve("feedback_flywheel.py")).exists();
        String source = """
                import hashlib, json, pathlib, sys
                sys.path.insert(0, sys.argv[1])
                import feedback_flywheel as f
                path = pathlib.Path(sys.argv[2])
                bundle = json.loads(path.read_text(encoding='utf-8'))
                expected = bundle.pop('fingerprintSha256')
                actual = hashlib.sha256(json.dumps(bundle, sort_keys=True, separators=(',', ':'), ensure_ascii=True).encode('ascii')).hexdigest()
                assert actual == expected, (actual, expected)
                result = f.ingest_feedback_bundle(path)
                assert result['stats']['totalEscalationFeedback'] == 2, result['stats']
                assert result['stats']['duplicateFeedbackCount'] == 1, result['stats']
                assert result['stats']['invalidTransitionCount'] == 4, result['stats']
                bundle['redacted'] = False
                try:
                    f.ingest_feedback_bundle(bundle)
                    raise AssertionError('unredacted payload accepted')
                except ValueError:
                    pass
                print('JAVA_PYTHON_FLYWHEEL_CONTRACT_OK')
                """;
        Path log = dir.resolve("python-contract.log");
        var builder = new ProcessBuilder("python", "-B", "-c", source, scripts.toString(), bundle.toString())
                .redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().put("PYTHONDONTWRITEBYTECODE", "1");
        Process process = builder.start();
        if (!process.waitFor(30, TimeUnit.SECONDS)) { process.destroyForcibly(); throw new AssertionError("Offline Python ingest timed out"); }
        String output = Files.readString(log);
        assertThat(process.exitValue()).as(output).isZero(); assertThat(output).contains("JAVA_PYTHON_FLYWHEEL_CONTRACT_OK");
    }
}
