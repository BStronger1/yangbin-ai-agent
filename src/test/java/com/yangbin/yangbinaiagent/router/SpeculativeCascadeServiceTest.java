package com.yangbin.yangbinaiagent.router;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.governance.TaskTraceStore;
import com.yangbin.yangbinaiagent.rag.CitationVerifier;
import com.yangbin.yangbinaiagent.rag.CitationVerifier.EvidenceChunk;
import com.yangbin.yangbinaiagent.router.CascadeQualityGate.CascadePolicy;
import com.yangbin.yangbinaiagent.router.SpeculativeCascadeService.CascadeRequest;
import com.yangbin.yangbinaiagent.router.SpeculativeCascadeService.EscalationTarget;
import com.yangbin.yangbinaiagent.runtime.AgentEventBus;
import com.yangbin.yangbinaiagent.runtime.AgentRuntimeEvent;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.MDC;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.nio.file.Path;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static com.yangbin.yangbinaiagent.runtime.AgentRuntimeEvent.EventType.*;
import static org.assertj.core.api.Assertions.*;

class SpeculativeCascadeServiceTest {
    private static final List<EvidenceChunk> TEXT = List.of(new EvidenceChunk("1", "fixture", "Alpha latency is 42 ms."));
    private static final String GOOD = "Alpha latency is 42 ms[1].", BAD = "Alpha latency is 99 ms[1].";
    private static final String UNSUPPORTED = "Violet planet quartz[1].";
    private static final List<EvidenceChunk> TABLE = List.of(new EvidenceChunk("1", "table.md", """
            | Model | Accuracy (%) | Latency (ms) |
            | :--- | ---: | ---: |
            | Alpha | 96.88 | 42.3 |
            | Beta | 93.75 | 58.6 |
            """, "table", 1));
    private static final CascadeRequest REQUEST = new CascadeRequest("local", TEXT, false, 0.85, true);
    private static final CascadePolicy POLICY = new CascadePolicy(0.70, 0.65);
    private static final UserContext.User USER = new UserContext.User("a".repeat(32), "user");
    private final CascadeQualityGate gate = new CascadeQualityGate(new CitationVerifier());
    private final RouterProperties properties = new RouterProperties();
    private final ObjectMapper json = new ObjectMapper();
    private final AgentEventBus events = new AgentEventBus();
    private TaskTraceStore traces;
    private SpeculativeCascadeService service;

    @BeforeEach void setUp(@TempDir Path dir) {
        properties.setCascadeEnabled(true);
        traces = new TaskTraceStore(json, dir, Clock.systemUTC());
        service = new SpeculativeCascadeService(properties, gate, events, traces);
    }

    private static boolean unexpectedAdmission() { throw new AssertionError("Unexpected budget call"); }

    @Test void safeDefaultsAndSpringKebabCaseBinding() {
        var defaults = new RouterProperties();
        assertThat(defaults.isCascadeEnabled()).isFalse();
        assertThat(defaults.getCascadeMinFaithfulness()).isEqualTo(0.70);
        assertThat(defaults.getCascadeConfidenceReviewFloor()).isEqualTo(0.65);
        assertThat(defaults.getCascadeMaxEscalations()).isOne();
        var bound = new Binder(new MapConfigurationPropertySource(Map.of("app.router.cascade-enabled", "true",
                "app.router.cascade-min-faithfulness", "0.88", "app.router.cascade-confidence-review-floor", "0.41",
                "app.router.cascade-max-escalations", "100"))).bind("app.router", RouterProperties.class).get();
        assertThat(bound.isCascadeEnabled()).isTrue();
        assertThat(bound.getCascadeMinFaithfulness()).isEqualTo(.88);
        assertThat(bound.getCascadeConfidenceReviewFloor()).isEqualTo(.41);
        assertThat(bound.getCascadeMaxEscalations()).isOne();
        bound.setCascadeMinFaithfulness(Double.NaN);
        assertThat(bound.getCascadeMinFaithfulness()).isEqualTo(.70);
    }

    @Test void disabledAndPerRequestOptOutAreTransparent() {
        var calls = new ArrayList<String>();
        try (var ignored = UserContext.open(USER)) {
            for (boolean global : List.of(false, true)) {
                properties.setCascadeEnabled(global);
                var req = new CascadeRequest("flash", null, true, .01, !global);
                var result = service.execute(req, tier -> { calls.add(tier); return " not JSON "; },
                        SpeculativeCascadeServiceTest::unexpectedAdmission);
                assertThat(result.answer()).isEqualTo(" not JSON ");
                assertThat(result.cascaded()).isFalse();
                assertThat(result.draftVerdict()).isNull();
            }
        }
        assertThat(calls).containsExactly("flash", "flash");
        assertThat(events.stats().publishedCount()).isZero();
        assertThat(service.stats().evaluatedCount()).isZero();
    }

    @Test void passingDraftNeverReservesBudget() {
        var result = service.execute(REQUEST, tier -> GOOD, SpeculativeCascadeServiceTest::unexpectedAdmission);
        assertThat(result.selectedVerdict().passed()).isTrue();
        assertThat(result.selectedVerdict().faithfulnessScore()).isOne();
        assertThat(result.cascaded()).isFalse();
        assertThat(result.finalTier()).isEqualTo("local");
        assertThat(service.stats().triggeredCount()).isZero();
    }

    @Test void numericTamperingRecoversOnStrongestTier() {
        var result = service.execute(REQUEST, tier -> tier.equals("local") ? BAD : GOOD, () -> true);
        assertThat(result.answer()).isEqualTo(GOOD);
        assertThat(result.finalTier()).isEqualTo("pro");
        assertThat(result.recovered()).isTrue();
        assertThat(result.triggerReason()).isEqualTo("citation_tampering_or_misbind");
        assertThat(result.draftVerdict().unsupportedNumericCount()).isOne();
        assertThat(result.escalationVerdict().passed()).isTrue();
    }

    @Test void wrongRowWithExistingValueRecoversOnMultimodalTier() {
        var req = new CascadeRequest("mm_local_vlm", TABLE, false, .91, true);
        var result = service.execute(req, tier -> tier.equals("mm_local_vlm")
                ? "Alpha Accuracy 93.75%[1]." : "Alpha Accuracy 96.88%[1].", () -> true);
        assertThat(result.draftVerdict().misboundTableCount()).isOne();
        assertThat(result.draftVerdict().unsupportedNumericCount()).isZero();
        assertThat(result.recovered()).isTrue();
        assertThat(result.finalTier()).isEqualTo("mm_cloud_vlm");
    }

    @Test void jsonMustBeOneCompleteContainerAndCanBeRepaired() {
        for (String bad : List.of("null", "42", "true", "\"abc\"", "{} []", "[] trailing", "{\"x\":",
                "{\"x\":1,\"x\":2}", "[1,]", "[NaN]", "```json\n{}\n```"))
            assertThat(gate.evaluate(bad, null, true, .9, "local", POLICY).triggerReason()).as(bad).isEqualTo("invalid_json");
        var req = new CascadeRequest("flash", null, true, .91, true);
        var result = service.execute(req, tier -> tier.equals("flash") ? "{broken}" : "[{\"ok\":true}]", () -> true);
        assertThat(result.triggerReason()).isEqualTo("invalid_json");
        assertThat(result.recovered()).isTrue();
        assertThat(gate.evaluate(" {} ", null, true, .9, "local", POLICY).passed()).isTrue();
    }

    @Test void incompleteIsNotSimplyAnAnswerLengthCheck() {
        for (String bad : Arrays.asList(null, " ", "不知道。", "I can't answer.", "结果是…", "answer[12", "```java\nfoo", "done [truncated]"))
            assertThat(gate.evaluate(bad, null, false, .9, "local", POLICY).triggerReason()).as(bad).isEqualTo("empty_or_truncated");
        for (String valid : List.of("42", "是", "```\ndone\n```", "缺少原始记录，无法确定负责人。"))
            assertThat(gate.evaluate(valid, null, false, .9, "local", POLICY).passed()).as(valid).isTrue();
    }

    @Test void invalidReferenceAndLowFaithfulnessHaveDistinctReasons() {
        var invalid = gate.evaluate("Alpha[99].", TEXT, false, .5, "local", POLICY);
        assertThat(invalid.invalidCitationCount()).isOne();
        assertThat(invalid.triggerReason()).isEqualTo("citation_tampering_or_misbind");
        var mixed = gate.evaluate(GOOD + " " + UNSUPPORTED, TEXT, false, .9, "local", POLICY);
        assertThat(mixed.faithfulnessScore()).isEqualTo(.5);
        assertThat(mixed.triggerReason()).isEqualTo("low_faithfulness");
        properties.setCascadeMinFaithfulness(.5);
        assertThat(service.execute(REQUEST, tier -> GOOD + " " + UNSUPPORTED,
                SpeculativeCascadeServiceTest::unexpectedAdmission).selectedVerdict().passed()).isTrue();
    }

    @Test void confidenceReviewRequiresActualSupportNotJustProvidedEvidence() {
        for (double score : List.of(.64, Double.NaN)) {
            assertThat(gate.evaluate("Alpha", TEXT, false, score, "local", POLICY).triggerReason()).isEqualTo("low_confidence_unverified");
            assertThat(gate.evaluate(GOOD, TEXT, false, score, "local", POLICY).passed()).isTrue();
        }
        assertThat(gate.evaluate("Alpha", List.of(), false, .65, "local", POLICY).passed()).isTrue();
    }

    @Test void highestAndUnknownTiersNeverRetryOrReserve() {
        for (String tier : List.of("pro", "mm_cloud_vlm", "custom")) {
            var req = new CascadeRequest(tier, null, false, .99, true);
            var result = service.execute(req, t -> "...", SpeculativeCascadeServiceTest::unexpectedAdmission);
            assertThat(result.cascaded()).isFalse();
            assertThat(result.fallbackReason()).isEqualTo("no_stronger_tier");
        }
        assertThat(service.stats().keptDraftCount()).isEqualTo(3);
    }

    @Test void zeroLimitIsAuditOnly() {
        properties.setCascadeMaxEscalations(-2);
        assertThat(properties.getCascadeMaxEscalations()).isZero();
        var result = service.execute(REQUEST, tier -> BAD, SpeculativeCascadeServiceTest::unexpectedAdmission);
        assertThat(result.fallbackReason()).isEqualTo("escalation_disabled");
        assertThat(result.answer()).isEqualTo(BAD);
    }

    @Test void deniedOrUnavailableBudgetKeepsExactDraft() {
        var calls = new AtomicInteger();
        for (boolean broken : List.of(false, true)) {
            var result = service.execute(REQUEST, tier -> { calls.incrementAndGet(); return BAD; }, () -> {
                if (broken) throw new IllegalStateException("unavailable");
                return false;
            });
            assertThat(result.cascaded()).isFalse();
            assertThat(result.fallbackReason()).isEqualTo("budget_denied");
            assertThat(result.answer()).isEqualTo(BAD);
        }
        assertThat(calls).hasValue(2);
        assertThat(service.stats().budgetDeniedCount()).isEqualTo(2);
    }

    @Test void exceptionDuringEscalationCannotEraseDraftOrLeakFailureText() throws Exception {
        var result = UserContext.call(USER, () -> service.execute(REQUEST, tier -> {
            if (tier.equals("pro")) throw new IllegalStateException("private provider detail");
            return BAD;
        }, () -> true));
        assertThat(result.cascaded()).isTrue();
        assertThat(result.recovered()).isFalse();
        assertThat(result.fallbackReason()).isEqualTo("escalation_failed");
        assertThat(result.answer()).isEqualTo(BAD);
        assertThat(service.stats().escalationFailedCount()).isOne();
        var recent = events.recent(USER.id(), 10);
        assertThat(recent.getLast().eventType()).isEqualTo(CASCADE_FALLBACK);
        assertThat(recent.getLast().metrics()).containsEntry("cascadeReason", "escalation_failed");
        assertThat(json.writeValueAsString(recent)).doesNotContain("private provider detail", BAD);
    }

    @Test void initialErrorPropagatesWithoutInventingADraft() {
        assertThatThrownBy(() -> service.execute(REQUEST, tier -> { throw new IllegalStateException(); },
                SpeculativeCascadeServiceTest::unexpectedAdmission)).isInstanceOf(IllegalStateException.class);
        assertThat(service.stats().evaluatedCount()).isZero();
    }

    @Test void nextTierIsNotARecursiveChainAndTiesKeepDraft() {
        properties.setCascadeMaxEscalations(Integer.MAX_VALUE);
        for (String initial : List.of("local", "mm_ocr_text")) {
            var calls = new ArrayList<String>();
            var admits = new AtomicInteger();
            var req = new CascadeRequest(initial, TEXT, false, .92, true, EscalationTarget.NEXT);
            var result = service.execute(req, tier -> {
                calls.add(tier);
                return tier.equals(initial) ? BAD : "";
            }, () -> admits.incrementAndGet() > 0);
            assertThat(calls).containsExactly(initial, initial.equals("local") ? "flash" : "mm_local_vlm");
            assertThat(admits).hasValue(1);
            assertThat(result.escalationDidNotImprove()).isTrue();
            assertThat(result.finalTier()).isEqualTo(initial);
            assertThat(result.answer()).isEqualTo(BAD);
        }
        assertThat(service.stats().keptDraftCount()).isEqualTo(2);
    }

    @Test void strictlyBetterStillFailingScoreIsReportedNotRelabelledAsPassed() {
        var result = service.execute(REQUEST, tier -> tier.equals("local") ? UNSUPPORTED : GOOD + " " + UNSUPPORTED, () -> true);
        assertThat(result.recovered()).isTrue();
        assertThat(result.selectedVerdict().passed()).isFalse();
        assertThat(result.selectedVerdict().faithfulnessScore()).isEqualTo(.5);
        var corrupt = service.execute(REQUEST, tier -> tier.equals("local") ? UNSUPPORTED : GOOD + " " + BAD, () -> true);
        assertThat(corrupt.escalationDidNotImprove()).isTrue();
        assertThat(corrupt.answer()).isEqualTo(UNSUPPORTED);
    }

    @Test void recoveryEventDistinguishesScoreGainFromPassingAndDoesNotStringifyContent() {
        var result = UserContext.call(USER, () -> service.execute(REQUEST,
                tier -> tier.equals("local") ? UNSUPPORTED : GOOD + " " + UNSUPPORTED, () -> true));
        var recovered = events.recent(USER.id(), 1).getFirst();
        assertThat(recovered.eventType()).isEqualTo(CASCADE_RECOVERED);
        assertThat(recovered.metrics()).containsEntry("passed", false).containsEntry("cascadeReason", "low_faithfulness");
        assertThat(REQUEST.toString() + result).doesNotContain("Alpha", "fixture", "quartz");
    }

    @Test void eventsAreSynchronousCorrelatedOwnerScopedAndContentFree() throws Exception {
        var observed = new ArrayList<AgentRuntimeEvent>();
        try (var subscription = events.subscribe(observed::add);
             var ignored = MDC.putCloseable("requestId", "private prompt");
             var trace = MDC.putCloseable("traceId", "private evidence")) {
            UserContext.call(USER, () -> service.execute(REQUEST, tier -> tier.equals("local") ? BAD : GOOD, () -> true));
        }
        assertThat(observed).extracting(AgentRuntimeEvent::eventType)
                .containsExactly(CASCADE_EVALUATED, CASCADE_ESCALATED, CASCADE_RECOVERED);
        assertThat(observed).extracting(AgentRuntimeEvent::requestId).containsOnly(observed.getFirst().requestId());
        assertThat(events.recent(USER.id(), 10)).isEqualTo(observed);
        assertThat(events.recent("admin", 10)).isEmpty();
        assertThat(json.writeValueAsString(observed)).doesNotContain("Alpha", "fixture", "private");
        assertThat(AgentRuntimeEvent.validCascadeReason("private prompt")).isFalse();
        service.execute(REQUEST, tier -> GOOD, SpeculativeCascadeServiceTest::unexpectedAdmission);
        assertThat(events.stats().publishedCount()).isEqualTo(3);
    }

    @Test void traceStorePersistsSanitizedCascadeSpanOnTaskCompletion() throws Exception {
        String request = UUID.randomUUID().toString();
        try (var ignored = MDC.putCloseable("requestId", request)) {
            UserContext.call(USER, () -> service.execute(REQUEST, tier -> BAD, () -> false));
        }
        traces.completeTaskTrace(USER.id(), request, "SUCCEEDED", "work");
        var record = traces.getTrace(USER.id(), request);
        assertThat(record.spans()).hasSize(1);
        var span = record.spans().getFirst();
        assertThat(span.kind()).isEqualTo("cascade");
        assertThat(span.name()).isEqualTo("cascade");
        assertThat(span.meta()).containsEntry("fallback", true).containsEntry("cascadeReason", "budget_denied")
                .containsEntry("tier", "local").containsEntry("passed", false);
        assertThat(json.writeValueAsString(record)).doesNotContain("Alpha", "fixture", "99 ms");
        assertThat(traces.listTraces("admin", null, 10)).isEmpty();
    }

    @Test void statusSupportsLegacyConstructionAndDoesNotExposeOtherOwners() {
        var router = new SmartRouterService(properties, null, null);
        assertThat(json.valueToTree(router.status()).path("cascade").path("enabled").asBoolean(true)).isFalse();
        router.setCascadeService(service);
        try (var ignored = UserContext.open(USER)) {
            service.execute(REQUEST, tier -> BAD, () -> false);
            var status = json.valueToTree(router.status()).path("cascade");
            assertThat(status.path("enabled").asBoolean()).isTrue();
            assertThat(status.path("budgetDeniedCount").asInt()).isOne();
        }
        var other = UserContext.call(UserContext.ADMIN, router::status);
        assertThat(json.valueToTree(other).path("cascade").path("evaluatedCount").asInt(-1)).isZero();
    }

    @Test void concurrentCountsAreCoherentAndSnapshotsAreImmutable() throws Exception {
        int n = 120;
        try (var pool = Executors.newFixedThreadPool(8)) {
            var tasks = IntStream.range(0, n).mapToObj(i -> pool.submit(() -> service.execute(REQUEST, tier -> {
                if (tier.equals("local")) return BAD;
                if (i % 3 == 1) throw new IllegalStateException();
                return GOOD;
            }, () -> i % 3 != 0))).toList();
            for (var task : tasks) task.get();
        }
        var stats = service.stats();
        assertThat(stats.evaluatedCount()).isEqualTo(n);
        assertThat(stats.triggeredCount()).isEqualTo(n);
        assertThat(stats.recoveredCount()).isEqualTo(40);
        assertThat(stats.keptDraftCount()).isEqualTo(80);
        assertThat(stats.budgetDeniedCount()).isEqualTo(40);
        assertThat(stats.escalationFailedCount()).isEqualTo(40);
        assertThat(stats.avgGateLatencyMs()).isPositive();
        assertThat(stats.triggerReasons()).containsOnly(entry("citation_tampering_or_misbind", (long) n));
        assertThatThrownBy(() -> stats.triggerReasons().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test void measureWarmGateOnShortOfflineFixtures() {
        int warmup = 240, samples = 800;
        long[] nanos = new long[samples];
        for (int i = 0; i < warmup + samples; i++) {
            var verdict = switch (i % 4) {
                case 0 -> gate.evaluate("Hello", List.of(), false, .9, "local", POLICY);
                case 1 -> gate.evaluate("{\"tool\":[]}", List.of(), true, .9, "local", POLICY);
                case 2 -> gate.evaluate(BAD, TEXT, false, .9, "local", POLICY);
                default -> gate.evaluate("Alpha Accuracy 93.75%[1].", TABLE, false, .9, "local", POLICY);
            };
            if (i >= warmup) nanos[i - warmup] = verdict.gateLatencyNanos();
        }
        Arrays.sort(nanos);
        System.out.printf(Locale.ROOT, "CASCADE_GATE samples=%d warmup=%d avgNs=%.1f p50Ns=%d p95Ns=%d maxNs=%d%n",
                samples, warmup, Arrays.stream(nanos).average().orElseThrow(), nanos[399], nanos[759], nanos[799]);
        assertThat(nanos[0]).isPositive(); // Do not make a deterministic functional test depend on machine load.
    }
}
