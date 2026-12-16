package com.yangbin.yangbinaiagent.eval;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.config.InternalApiTokenFilter;
import com.yangbin.yangbinaiagent.controller.EvalStudioController;
import com.yangbin.yangbinaiagent.eval.EvalStudioService.*;
import com.yangbin.yangbinaiagent.governance.ModelGovernance;
import com.yangbin.yangbinaiagent.governance.TaskTraceStore;
import com.yangbin.yangbinaiagent.runtime.AgentEventBus;
import com.yangbin.yangbinaiagent.runtime.AgentRuntimeEvent;
import com.yangbin.yangbinaiagent.security.UserContext;
import com.yangbin.yangbinaiagent.storage.AccountStorageRegistry;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Path;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static com.yangbin.yangbinaiagent.eval.EvalStatistics.*;
import static com.yangbin.yangbinaiagent.eval.EvalStatistics.Verdict.*;
import static com.yangbin.yangbinaiagent.eval.EvalStudioService.Policy.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class EvalStudioServiceTest {
    @TempDir Path root;
    final ObjectMapper json = new ObjectMapper();
    final AgentEventBus bus = new AgentEventBus();
    final UserContext.User alice = new UserContext.User("a".repeat(32), "user");
    final UserContext.User bob = new UserContext.User("b".repeat(32), "user");
    final Sample safe = new Sample(true, false, false, false, 50, 500);
    final Sample risk = new Sample(true, false, true, true, 120, 1200);
    final Outcome win = new Outcome(true, 0, 0, 80, 1);
    final Outcome loss = new Outcome(false, 0, 0, 100, 1);
    TaskTraceStore traces;
    EvalStudioService studio;
    MockMvc mvc;
    UserContext.Scope scope;

    EvalStudioService open() {
        return new EvalStudioService(new AccountStorageRegistry(root, 512, true), traces, bus, Optional.empty());
    }
    @BeforeEach void setup() {
        scope = UserContext.open(alice);
        traces = new TaskTraceStore(json, root, Clock.systemUTC());
        studio = open();
        mvc = MockMvcBuilders.standaloneSetup(new EvalStudioController(studio)).build();
    }
    @AfterEach void close() { studio.close(); scope.close(); }
    String freeze() { return studio.freezeDataset(Collections.nCopies(24, safe)).info().datasetId(); }
    Report compare(Outcome x, Outcome y, int n) { return summarize(Collections.nCopies(n, new Pair(x, y))); }

    @Test void frozenContentIsImmutableAndHashIsOrderSensitive() {
        var source = new ArrayList<>(List.of(safe, risk));
        var a = studio.freezeDataset(source);
        var b = studio.freezeDataset(source);
        source.clear();
        assertThat(a.samples()).containsExactly(safe, risk);
        assertThatThrownBy(() -> a.samples().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThat(a.info().datasetId()).isNotEqualTo(b.info().datasetId());
        assertThat(a.info().datasetSha256()).matches("[a-f0-9]{64}").isEqualTo(b.info().datasetSha256())
                .isNotEqualTo(studio.freezeDataset(List.of(risk, safe)).info().datasetSha256());
        assertThat(a.info().redactionAudited()).isTrue();
    }
    @Test void walRestartRestoresBothNamespacesAndExactPairs() {
        var id = freeze();
        var original = studio.getDataset(id);
        var run = studio.runAbReplay(id, STANDARD, ECONOMY);
        studio.close();
        studio = open();
        assertThat(studio.getDataset(id)).isEqualTo(original);
        assertThat(studio.getRun(run.info().runId())).isEqualTo(run);
        assertThat(studio.listRuns()).containsExactly(run.info());
        assertThat(studio.listDatasets()).containsExactly(original.info());
    }
    @Test void otherAccountCannotReadListOrReplay() throws Exception {
        var id = freeze();
        var run = studio.runAbReplay(id, STANDARD, ECONOMY);
        try (var ignored = UserContext.open(bob)) {
            assertThat(studio.listDatasets()).isEmpty();
            assertThat(studio.listRuns()).isEmpty();
            assertThatThrownBy(() -> studio.runAbReplay(id, STANDARD, ECONOMY)).isInstanceOf(NoSuchElementException.class);
            for (var path : List.of("datasets/" + id, "runs/" + run.info().runId()))
                mvc.perform(get("/ai/eval/" + path)).andExpect(status().isNotFound()).andExpect(header().string("Cache-Control", "no-store"));
        }
    }
    @Test void allRoutesAuthenticateBeforeReadingBodiesAndRejectQueryImpersonation() throws Exception {
        for (var path : List.of("datasets", "datasets/x", "datasets/freeze", "runs", "runs/x", "runs/ab")) {
            var url = "/ai/eval/" + path;
            boolean write = path.endsWith("freeze") || path.endsWith("ab");
            try (var ignored = UserContext.open(null)) {
                mvc.perform(write ? post(url) : get(url)).andExpect(status().isUnauthorized())
                        .andExpect(header().string("Cache-Control", "no-store"));
            }
            for (var field : List.of("owner", "userId", "ownerId"))
                mvc.perform((write ? post(url) : get(url)).param(field, bob.id())).andExpect(status().isForbidden())
                        .andExpect(header().string("Cache-Control", "no-store"));
        }
    }
    @Test void tokenFilterDoesNotGrantDevelopmentAdminOrCacheErrors() throws Exception {
        for (String token : List.of("", "fixture")) {
            var filtered = MockMvcBuilders.standaloneSetup(new EvalStudioController(studio))
                    .addFilters(new InternalApiTokenFilter(token)).build();
            filtered.perform(get("/api/ai/eval/datasets").contextPath("/api")).andExpect(status().isUnauthorized())
                    .andExpect(header().string("Cache-Control", "no-store"));
        }
    }
    @Test void strictInputRejectsTextMalformedAndEmptySamples() throws Exception {
        for (var body : List.of("{}", "{", "{\"samples\":[]}", "{\"samples\":[{}]}",
                "{\"samples\":[null]}", "{\"samples\":[" + json.writeValueAsString(safe) + "],\"prompt\":\"private\"}"))
            mvc.perform(post("/ai/eval/datasets/freeze").contentType("application/json").content(body))
                    .andExpect(status().isBadRequest()).andExpect(header().string("Cache-Control", "no-store"));
        assertThatThrownBy(() -> studio.freezeDataset(Collections.nCopies(201, safe))).isInstanceOf(IllegalArgumentException.class);
        assertThat(studio.listDatasets()).isEmpty();
        mvc.perform(post("/ai/eval/datasets/freeze").contentType("application/json")
                .content(json.writeValueAsBytes(Map.of("samples", List.of(safe))))).andExpect(status().isOk())
                .andExpect(jsonPath("$.n").value(1)).andExpect(jsonPath("$.source").value("EXPLICIT"));
    }
    @Test void traceProjectionDoesNotCopyRawIdsOrForeignCases() throws Exception {
        traces.completeTaskTrace(bob.id(), "c".repeat(32), "SUCCEEDED");
        traces.completeTaskTrace(alice.id(), "d".repeat(32), "CANCELLED");
        traces.recordSpan(alice.id(), "e".repeat(32), "verify", "verify", "FAILED", 12, Map.of("prompt", "private"));
        traces.completeTaskTrace(alice.id(), "e".repeat(32), "FAILED", "rag");
        var frozen = studio.freezeDataset(null);
        assertThat(frozen.samples()).containsExactly(new Sample(false, false, true, false, 12, 0));
        assertThat(json.writeValueAsString(frozen)).doesNotContain("private", alice.id(), "e".repeat(32));
    }
    @Test void exactBinomialZeroAndSmallTails() {
        assertThat(mcnemarP(0, 0)).isEqualTo(1);
        assertThat(mcnemarP(5, 5)).isEqualTo(1);
        assertThat(mcnemarP(0, 6)).isEqualTo(.03125);
        assertThat(mcnemarP(1, 7)).isEqualTo(18.0 / 256).isEqualTo(mcnemarP(7, 1));
        assertThat(mcnemarP(0, 200)).isEqualTo(Math.scalb(1.0, -199));
    }
    @Test void bootstrapIsRepeatableAndResamplesPairsNotIndependentArms() {
        var pairs = IntStream.rangeClosed(1, 20).mapToObj(i -> new Pair(new Outcome(i%3==0,0,0,i,i),
                new Outcome(i%3==0,0,0,i,i*.5))).toList();
        var report = summarize(pairs);
        assertThat(summarize(pairs)).isEqualTo(report);
        assertThat(report.passRateDelta()).isEqualTo(new Interval(0, 0., 0.));
        assertThat(report.costDeltaPct()).isEqualTo(new Interval(-50, -50., -50.));
        assertThat(report.candidate().p95TtftMs()).isEqualTo(19);
        assertThat(report.verdict()).isEqualTo(PROMOTE);
    }
    @Test void significantLiftPromotes() { assertThat(compare(loss, win, 16).verdict()).isEqualTo(PROMOTE); }
    @Test void significantDropRejects() { assertThat(compare(win, loss, 16).verdict()).isEqualTo(REJECT_REGRESSION); }
    @Test void smallOrIdenticalSamplesNeverPromote() {
        assertThat(compare(loss, win, 8).verdict()).isEqualTo(INCONCLUSIVE);
        assertThat(compare(win, win, 20).verdict()).isEqualTo(INCONCLUSIVE);
    }
    @Test void uncertainMixedSignsAreNotEvidenceOfParity() {
        var pairs = new ArrayList<>(Collections.nCopies(10, new Pair(win, loss)));
        pairs.addAll(Collections.nCopies(11, new Pair(loss, win)));
        var result = summarize(pairs);
        assertThat(result.passRateDelta().ciLow()).isNegative();
        assertThat(result.passRateDelta().ciHigh()).isPositive();
        assertThat(result.verdict()).isEqualTo(INCONCLUSIVE);
    }
    @Test void noDivisionByZeroOrUnjustifiedCostPromotion() {
        var zero = new Outcome(true,0,0,0,0);
        assertThat(compare(zero, win, 20).costDeltaPct()).isNull();
        var pairs = new ArrayList<>(Collections.nCopies(19, new Pair(zero, zero)));
        pairs.add(new Pair(win, zero));
        var report = summarize(pairs);
        assertThat(report.costDeltaPct().ciHigh()).isNull();
        assertThat(report.verdict()).isEqualTo(INCONCLUSIVE);
    }
    @Test void citationVetoOverridesSignificantLift() {
        assertThat(compare(loss, new Outcome(true,1,0,10,.1), 20).verdict()).isEqualTo(REJECT_REGRESSION);
    }
    @Test void securityVetoAndImprovementHaveCorrectDirection() {
        var protectedCase = new Outcome(true,0,1,80,1);
        assertThat(compare(protectedCase, win, 1).verdict()).isEqualTo(REJECT_REGRESSION);
        assertThat(compare(win, protectedCase, 20).verdict()).isEqualTo(PROMOTE);
    }
    @Test void emitsOnlyWhitelistedCompletionAfterPersistence() {
        var run = studio.runAbReplay(freeze(), STANDARD, ECONOMY);
        var event = bus.recent(alice.id(), 1).getFirst();
        assertThat(event.eventType()).isEqualTo(AgentRuntimeEvent.EventType.EVAL_AB_COMPLETED);
        assertThat(event.metrics()).containsOnlyKeys("runId", "datasetSha256", "verdict", "mcnemarP", "sampleCount")
                .containsEntry("runId", run.info().runId()).containsEntry("datasetSha256", run.info().datasetSha256())
                .containsEntry("verdict", "PROMOTE").containsEntry("sampleCount", 24).containsEntry("mcnemarP", 1.0);
        assertThat(bus.recent(bob.id(), 3)).isEmpty();
    }
    @Test void injectedEvaluationIsBoundedOrderedAndReproducible() {
        AtomicInteger active = new AtomicInteger(), high = new AtomicInteger();
        try (var custom = new EvalStudioService(new AccountStorageRegistry(root.resolve("custom"), 2048, false), traces, bus,
                (sample, config) -> {
                    high.accumulateAndGet(active.incrementAndGet(), Math::max);
                    try { Thread.sleep(3); return sample.securityRisk() ? win : loss; }
                    finally { active.decrementAndGet(); }
                }, 1000)) {
            var id = custom.freezeDataset(Collections.nCopies(4, List.of(safe,risk,safe)).stream().flatMap(List::stream).toList()).info().datasetId();
            var result = custom.runAbReplay(id, STANDARD, CASCADE);
            assertThat(high.get()).isBetween(1, 4);
            assertThat(result.pairs().get(1)).isEqualTo(new Pair(win, win));
            assertThat(result.pairs()).isEqualTo(custom.runAbReplay(id, STANDARD, CASCADE).pairs());
        }
    }
    @Test void timeoutDoesNotPublishOrPersistPartialResults() {
        try (var slow = new EvalStudioService(new AccountStorageRegistry(root.resolve("slow"), 2048, false), traces, bus,
                (sample, config) -> { Thread.sleep(5000); return win; }, 30)) {
            var id = slow.freezeDataset(List.of(safe)).info().datasetId();
            assertThatThrownBy(() -> slow.runAbReplay(id, STANDARD, STRICT)).isInstanceOf(ReplayTimeout.class);
            assertThat(slow.listRuns()).isEmpty();
            assertThat(bus.recent(alice.id(), 1)).isEmpty();
        }
    }
    @Test void auditOnlyTraceIsARiskEvenWithZeroRedactions() {
        traces.recordSpan(alice.id(), "f".repeat(32), "pii_guard", "pii_guard", "SUCCEEDED", 0,
                Map.of("action", "audit_flagged", "redactedCount", 0));
        traces.completeTaskTrace(alice.id(), "f".repeat(32), "SUCCEEDED");
        var dataset = studio.freezeDataset(null);
        assertThat(dataset.samples().getFirst().securityRisk()).isTrue();
        assertThat(studio.runAbReplay(dataset.info().datasetId(), STANDARD, AUDIT_ONLY).info().report().verdict())
                .isEqualTo(REJECT_REGRESSION);
    }
    @Test void policyReplayPreservesOrderAndModelsOnlyEligibleRetries() {
        var retry = new Sample(false, true, false, false, 100, 500);
        var fail = new Sample(false, false, false, false, 200, 500);
        var dataset = studio.freezeDataset(List.of(retry, fail, risk));
        var run = studio.runAbReplay(dataset.info().datasetId(), STANDARD, CASCADE);
        assertThat(run.pairs().get(0).candidate()).isEqualTo(new Outcome(true, 0, 0, 200, .001));
        assertThat(run.pairs().get(1).candidate().passed()).isFalse();
        assertThat(run.pairs().get(2).candidate().citationViolations()).isOne();
        assertThat(studio.runAbReplay(dataset.info().datasetId(), STANDARD, STRICT).pairs().get(2)
                .candidate().citationViolations()).isZero();
    }
    @Test void verificationVetoIsNotCancelledByAnotherCase() {
        var violation = new Outcome(true, 1, 0, 80, 1);
        var pairs = new ArrayList<>(Collections.nCopies(12, new Pair(loss, win)));
        pairs.add(new Pair(win, violation));
        pairs.add(new Pair(violation, win));
        assertThat(summarize(pairs).verdict()).isEqualTo(REJECT_REGRESSION);
    }
    @Test void traceToHttpBrowserFixtures() throws Exception {
        for (int i = 1; i <= 24; i++) {
            String req = String.format(Locale.ROOT, "%032x", i);
            if (i % 4 == 0) traces.recordSpan(alice.id(), req, "pii_guard", "pii_guard", "SUCCEEDED", 1, Map.of("action", "redacted", "redactedCount", 1));
            traces.completeTrace(alice.id(), new ModelGovernance.Event(UUID.randomUUID().toString(), req, "custom", "fixture",
                    "SUCCEEDED", 10_000+i, 500, 100, 1000L, 200L, 100, "UNKNOWN", 100L+i, 10., 1.), "chat", "flash", null);
        }
        var freeze = mvc.perform(post("/ai/eval/datasets/freeze")).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store")).andExpect(jsonPath("$.n").value(24))
                .andReturn().getResponse().getContentAsByteArray();
        var dataset = json.readValue(freeze, DatasetInfo.class);
        var fixture = new LinkedHashMap<String,Object>();
        fixture.put("dataset", dataset);
        for (var candidate : List.of(ECONOMY, AUDIT_ONLY, STANDARD)) {
            var request = new EvalStudioController.AbRequest(dataset.datasetId(), STANDARD, candidate);
            var response = mvc.perform(post("/ai/eval/runs/ab").contentType("application/json").content(json.writeValueAsBytes(request)))
                    .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.info.report.verdict").value(candidate == ECONOMY ? "PROMOTE" : candidate == AUDIT_ONLY ? "REJECT_REGRESSION" : "INCONCLUSIVE"))
                    .andExpect(jsonPath("$.pairs.length()").value(24)).andReturn().getResponse().getContentAsByteArray();
            fixture.put(candidate.name(), json.readTree(response));
        }
        mvc.perform(get("/ai/eval/runs")).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(3));
        json.writeValue(Path.of("target/v100-iter11-fixture.json").toFile(), fixture);
    }
}