package com.yangbin.yangbinaiagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.controller.GovernanceController;
import com.yangbin.yangbinaiagent.governance.ModelGovernance;
import com.yangbin.yangbinaiagent.governance.TaskTraceStore;
import com.yangbin.yangbinaiagent.rag.KnowledgeService;
import com.yangbin.yangbinaiagent.router.*;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.MDC;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class TaskTraceStoreTest {
    @TempDir Path dir;
    private final ObjectMapper json = new ObjectMapper();
    private final String owner = "a".repeat(32), other = "b".repeat(32), request = "c".repeat(32);
    private final StepClock clock = new StepClock(10_000);
    private final UserContext.User user = new UserContext.User(owner, "user");
    private static class StepClock extends Clock {
        final AtomicLong time;
        StepClock(long time) { this.time = new AtomicLong(time); }
        void advance(long delta) { time.addAndGet(delta); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return Instant.ofEpochMilli(millis()); }
        @Override public long millis() { return time.get(); }
    }
    private TaskTraceStore store() { return new TaskTraceStore(json, dir, clock); }
    private ModelGovernance.Event event(String req, long start, long duration, String status, Double router) {
        return new ModelGovernance.Event(UUID.randomUUID().toString(), req, "deepseek", "deepseek-v4.1-flash-1017",
                status, start, duration, 100, 10L, 5L, 100, "UNKNOWN", 20L, 10.0, router);
    }

    @Test void exactTimelineRetainsPreModelAndOverlappingOffsetsAndClearsBuffer() {
        var store = store();
        store.recordSpan(owner, request, "router", "routing", "SUCCEEDED", 100, Map.of("tier", "flash", "intent", "coding_debug_repair"));
        clock.advance(80);
        store.recordSpan(owner, request, "rag", "retrieval", "SUCCEEDED", 50, Map.of("retrievalMode", "HYBRID_RRF", "hitCount", 3));
        var trace = store.completeTrace(owner, event(request, 10080, 120, "SUCCEEDED", 100.0), "model_call", null, null);
        assertThat(trace.startedAt()).isEqualTo(9900);
        assertThat(trace.durationMs()).isEqualTo(300);
        assertThat(trace.routerTier()).isEqualTo("flash");
        assertThat(trace.taskType()).isEqualTo("coding_debug_repair");
        assertThat(trace.spans()).extracting(TaskTraceStore.TraceSpan::kind).containsExactly("router", "rag", "llm");
        assertThat(trace.spans()).extracting(TaskTraceStore.TraceSpan::offsetMs).containsExactly(0L, 130L, 180L);
        assertThat(trace.spans().getLast().meta()).containsEntry("ttftMs", 20L).containsEntry("outputTokens", 5L);
        assertThat(store.completeTrace(owner, event(request, 11000, 50, "SUCCEEDED", null), "chat", null, null).spans()).hasSize(1);
        assertThat(store.completeTrace(owner, event(null, 11000, 50, "SUCCEEDED", 30.0), "chat", null, null).spans())
                .extracting(TaskTraceStore.TraceSpan::kind).containsExactly("router", "llm");
    }

    @Test void sanitizesEveryFreeTextSurfaceAndPersistedReloadAndExport() throws Exception {
        var store = store(); String secret = "sk-private-secret-password-cookie";
        store.recordSpan(owner, request, "tool", secret, secret, 5, Map.of("prompt", secret, "completion", secret,
                "apiKey", secret, "tier", secret, "intent", secret, "retrievalMode", secret, "count", 2,
                "hitCount", secret, "latencyMs", Double.NaN));
        var dirty = new ModelGovernance.Event(UUID.randomUUID().toString(), request, secret, secret, "FAILED", 10000, 100,
                100, 1L, 2L, 100, secret, null, null, null);
        var trace = store.completeTrace(owner, dirty, secret, secret, secret);
        String disk = Files.readString(dir.resolve(owner).resolve("traces.jsonl"));
        assertThat(disk).doesNotContain(secret, "apiKey", "prompt", "completion", "cookie");
        assertThat(trace.taskType()).isEqualTo("model_call");
        assertThat(trace.provider()).isEqualTo("custom"); assertThat(trace.model()).isEqualTo("custom");
        assertThat(trace.failureCategory()).isEqualTo("model_error");
        assertThat(trace.spans().getFirst().meta()).containsKey("count").doesNotContainKeys("hitCount", "latencyMs");
        var export = new TaskTraceStore(json, dir, clock).exportEvalCase(owner, trace.traceId());
        assertThat(export).containsEntry("schemaVersion", "yangbin-eval-case-v1").containsEntry("redacted", true).doesNotContainKey("ownerId");
        assertThat(json.writeValueAsString(export)).doesNotContain(secret);
        // Untrusted on-disk edits are sanitized again at the API boundary.
        Files.writeString(dir.resolve(owner).resolve("traces.jsonl"), disk.replace("\"generation\"", "\"" + secret + "\"").replace("\"custom\"", "\"" + secret + "\""));
        assertThat(json.writeValueAsString(store.getTrace(owner, trace.traceId()))).doesNotContain(secret);
        String disguised = "gpt-4-alice-private-customer-data";
        var hostileModel = new ModelGovernance.Event(UUID.randomUUID().toString(), request, "openai", disguised, "FAILED", 11000, 1,
                100, null, null, 100, "UNKNOWN");
        var redacted = store.completeTrace(owner, hostileModel, "chat", null, null);
        assertThat(redacted.model()).isEqualTo("custom");
        assertThat(Files.readString(dir.resolve(owner).resolve("traces.jsonl"))).doesNotContain(disguised, secret);
    }

    @Test void ownerIsolationFiltersControllerAndInvalidIdentifiers() {
        var store = store();
        store.recordSpan(other, request, "rag", "retrieval", "SUCCEEDED", 5, Map.of("hitCount", 9));
        var failed = store.completeTrace(owner, event(request, 10000, 100, "FAILED", null), "chat", null, null);
        assertThat(failed.spans()).hasSize(1);
        store.completeTrace(owner, event(null, 10100, 10, "CANCELLED", null), "chat", null, null);
        store.completeTrace(owner, event(null, 10200, 10, "SUCCEEDED", null), "chat", null, null);
        assertThat(store.listTraces(owner, "abnormal", 200)).hasSize(2);
        assertThat(store.listTraces(owner, "FAILED", 50)).extracting(TaskTraceStore.TraceRecord::traceId).containsExactly(failed.traceId());
        assertThat(store.listTraces(owner, null, 1)).hasSize(1);
        assertThatThrownBy(() -> store.getTrace(other, failed.traceId())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.listTraces("../admin", null, 10)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.recordSpan(owner, "private prompt", "rag", "retrieval", "SUCCEEDED", 0, Map.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.recordSpan(owner, request, "private prompt", "retrieval", "SUCCEEDED", 0, Map.of())).isInstanceOf(IllegalArgumentException.class);
        var controller = new GovernanceController(null); controller.setTraceStore(store);
        try (var ignored = UserContext.open(user)) {
            assertThat(controller.trace(failed.traceId())).isEqualTo(store.getTrace(owner, failed.traceId()));
            assertThat(controller.exportEval(failed.traceId())).isEqualTo(store.exportEvalCase(owner, failed.traceId()));
        }
        try (var ignored = UserContext.open(new UserContext.User(other, "user"))) {
            assertThatThrownBy(() -> controller.trace(failed.traceId())).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> controller.exportEval(failed.traceId())).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test void retentionBoundAndRestartAndPendingLruBound() throws Exception {
        var store = store();
        for (int i = 0; i < 205; i++) store.completeTrace(owner, event(null, 10000 + i, 1, "SUCCEEDED", null), "chat", null, null);
        assertThat(store.listTraces(owner, null, 999)).hasSize(200);
        assertThat(store.listTraces(owner, null, 0)).hasSize(50);
        assertThat(store.listTraces(owner, null, 200).getLast().startedAt()).isEqualTo(10005);
        assertThat(new TaskTraceStore(json, dir, clock).listTraces(owner, null, 200)).hasSize(200);
        assertThat(Files.readAllLines(dir.resolve(owner).resolve("traces.jsonl"))).hasSize(200);
        List<String> requests = new ArrayList<>();
        for (int i = 0; i < 513; i++) {
            String id = UUID.randomUUID().toString(); requests.add(id);
            store.recordSpan(owner, id, "rag", "retrieval", "SUCCEEDED", 1, Map.of());
        }
        assertThat(store.completeTrace(owner, event(requests.getFirst(), 10000, 1, "SUCCEEDED", null), "chat", null, null).spans()).hasSize(1);
        assertThat(store.completeTrace(owner, event(requests.getLast(), 10000, 1, "SUCCEEDED", null), "chat", null, null).spans()).hasSize(2);
    }

    @Test void concurrentAppendsAreCompleteAndSymlinksAreRejected() throws Exception {
        var store = store();
        try (var workers = Executors.newFixedThreadPool(6)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 24; i++) futures.add(workers.submit(() -> store.completeTrace(owner, event(null, 10000, 1, "SUCCEEDED", null), "chat", null, null)));
            for (var future : futures) future.get(10, TimeUnit.SECONDS);
        }
        assertThat(store.listTraces(owner, null, 200)).hasSize(24);
        Path outside = Files.createDirectory(dir.resolve("outside")), link = dir.resolve(other);
        try { Files.createSymbolicLink(link, outside); }
        catch (java.io.IOException | UnsupportedOperationException unavailable) { org.junit.jupiter.api.Assumptions.assumeTrue(false, "Symlink creation unavailable"); }
        assertThatThrownBy(() -> store.listTraces(other, null, 10)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> store.completeTrace(other, event(null, 10000, 1, "SUCCEEDED", null), "chat", null, null)).isInstanceOf(IllegalStateException.class);
        try (var files = Files.list(outside)) { assertThat(files.count()).isZero(); }
    }

    @Test void optionalWiringCorrelatesRoutingRetrievalAndGovernanceWithoutConstructorChanges() throws Exception {
        var store = store();
        var gov = new ModelGovernance(json, dir, clock, new ModelGovernance.Limits(2, 4, 50, 100000, 512)); gov.setTraceStore(store);
        RouterProperties props = new RouterProperties(); props.setEnabled(true); props.setShadowOnly(true);
        SmartRouterClient client = mock(SmartRouterClient.class);
        when(client.route(any(), any())).thenReturn(new SmartRouterClient.Response("knowledge_rag_query", "deepseek-v4.1-flash-1017",
                "deepseek-v4.1-flash-1017", "flash", .9, .9, 12, "balanced", 50, false, Map.of(), null));
        var router = new SmartRouterService(props, client, null, clock); router.setTraceStore(store); router.setGovernance(gov);
        VectorStore vectors = mock(VectorStore.class);
        when(vectors.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(Document.builder().text("private document text").metadata(Map.of("owner", owner)).build()));
        var knowledge = new KnowledgeService(vectors); knowledge.setTraceStore(store);
        try (var ignored = UserContext.open(user)) {
            MDC.put("requestId", request);
            router.route("private prompt", "chat", "balanced", mock(ChatModel.class));
            assertThat(knowledge.search("private query")).hasSize(1);
            var lease = gov.reserve("deepseek", "deepseek-v4.1-flash-1017", 100);
            clock.advance(100); gov.finish(lease, 10L, 5L, "FAILED", 20L);
            var trace = store.getTrace(owner, lease.traceId());
            assertThat(trace.spans()).extracting(TaskTraceStore.TraceSpan::kind).contains("router", "rag", "llm");
            assertThat(trace.failureCategory()).isEqualTo("model_error");
            assertThat(trace.routerTier()).isEqualTo("flash");
            assertThat(trace.taskType()).isEqualTo("knowledge_rag_query");
            assertThat(trace.spans().stream().filter(s -> s.kind().equals("rag")).findFirst().orElseThrow().meta()).containsKey("hitCount");
            // Optional trace persistence failure cannot turn an already settled model call into a failure.
            TaskTraceStore broken = mock(TaskTraceStore.class);
            when(broken.completeTrace(any(), any(), any(), any(), any())).thenThrow(new IllegalStateException("unavailable"));
            gov.setTraceStore(broken); var second = gov.reserve("deepseek", "fixture", 100);
            assertThatCode(() -> gov.finish(second, 1L, 1L, "SUCCEEDED")).doesNotThrowAnyException();
            assertThat(gov.events().getFirst().status()).isEqualTo("SUCCEEDED");
        } finally { MDC.remove("requestId"); }
    }
}
