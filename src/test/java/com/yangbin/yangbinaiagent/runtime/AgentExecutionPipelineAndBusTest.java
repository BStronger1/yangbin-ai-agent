package com.yangbin.yangbinaiagent.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.config.InternalApiTokenFilter;
import com.yangbin.yangbinaiagent.controller.ArchitectureController;
import com.yangbin.yangbinaiagent.governance.ModelGovernance;
import com.yangbin.yangbinaiagent.governance.TaskTraceStore;
import com.yangbin.yangbinaiagent.router.RouterProperties;
import com.yangbin.yangbinaiagent.router.SmartRouterClient;
import com.yangbin.yangbinaiagent.router.SmartRouterService;
import com.yangbin.yangbinaiagent.security.UserContext;
import com.yangbin.yangbinaiagent.storage.AccountStorageRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.MDC;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static com.yangbin.yangbinaiagent.runtime.AgentRuntimeEvent.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AgentExecutionPipelineAndBusTest {
    private static final String A = "a".repeat(32), B = "b".repeat(32), REQUEST = "c".repeat(32), TRACE = "d".repeat(32);
    private static final String PRIVATE = "private-free-text-never-emit";
    private final ObjectMapper json = new ObjectMapper();
    private final AgentEventBus bus = new AgentEventBus();
    private final Clock clock = Clock.fixed(Instant.ofEpochMilli(10_000), ZoneOffset.UTC);
    private final List<String> calls = new ArrayList<>();
    @TempDir Path root;

    private PipelineContext context() { return new PipelineContext(A, REQUEST, TRACE, Workspace.CHAT, Stage.EXECUTION); }
    private ExecutionInterceptor hook(String name, int order, PipelineDecision decision) {
        return new ExecutionInterceptor() {
            public String id() { return name; }
            public int order() { return order; }
            public PipelineDecision before(PipelineContext ctx) { calls.add("in-" + name); return decision; }
            public void after(PipelineContext ctx) { calls.add("out-" + name); }
            public void onError(PipelineContext ctx, Throwable error) { calls.add("error-" + name); }
        };
    }
    private AgentRuntimeEvent event(String owner, long time, Map<String,Object> metrics) {
        return new AgentRuntimeEvent(null, TRACE, REQUEST, owner, Workspace.WORK, Stage.TRACE,
                EventType.TRACE_STORED, Status.SUCCEEDED, time, metrics);
    }

    @Test void sortedBeforeAndReverseAfterWithStableTiesAndScopedCorrelation() {
        var pipeline = new AgentExecutionPipeline(bus, List.of(hook("last", 75, PipelineDecision.ALLOW),
                hook("beta", 25, PipelineDecision.ALLOW), hook("alpha", 25, PipelineDecision.ALLOW)));
        assertThat(pipeline.interceptors()).extracting(AgentExecutionPipeline.InterceptorInfo::order)
                .containsExactly(10, 20, 25, 25, 75, 90);
        try (var ignored = MDC.putCloseable("requestId", B)) {
            var result = pipeline.execute(context(), () -> {
                assertThat(MDC.get("requestId")).isEqualTo(REQUEST);
                assertThat(MDC.get("traceId")).isEqualTo(TRACE);
                calls.add("action"); return 3;
            });
            assertThat(result.value()).isEqualTo(3);
            assertThat(result.decision()).isEqualTo(PipelineDecision.ALLOW);
            assertThat(MDC.get("requestId")).isEqualTo(B);
            assertThat(MDC.get("traceId")).isNull();
        }
        assertThat(calls).containsExactly("in-alpha", "in-beta", "in-last", "action", "out-last", "out-beta", "out-alpha");
        var events = bus.recent(A, 100);
        assertThat(events).extracting(AgentRuntimeEvent::eventType).containsSubsequence(EventType.PIPELINE_START,
                EventType.SECURITY_AUDIT, EventType.ACTION_START, EventType.ACTION_END, EventType.TELEMETRY, EventType.PIPELINE_END);
        assertThat(events.getLast().status()).isEqualTo(Status.SUCCEEDED);
        assertThat(events).allMatch(e -> e.requestId().equals(REQUEST) && e.traceId().equals(TRACE));
    }

    @Test void bothDecisionsSkipActionAndUnenteredHooksAndNeverEmitReasonsOrPayloads() throws Exception {
        for (var decision : List.of(PipelineDecision.block(PRIVATE, "DENIED"), PipelineDecision.shortCircuit(PRIVATE, PRIVATE))) {
            calls.clear();
            var pipeline = new AgentExecutionPipeline(bus, List.of(hook("first", 30, PipelineDecision.ALLOW),
                    hook("stop", 40, decision), hook("never", 50, PipelineDecision.ALLOW)));
            var result = pipeline.execute(context(), () -> { throw new AssertionError("must not execute"); });
            assertThat(result.decision()).isEqualTo(decision);
            assertThat(calls).containsExactly("in-first", "in-stop", "out-stop", "out-first");
            var events = bus.recent(A, 100);
            assertThat(events).extracting(AgentRuntimeEvent::eventType).contains(EventType.valueOf(decision.kind().name()))
                    .doesNotContain(EventType.ACTION_START);
            assertThat(events.getLast().status()).isEqualTo(decision.kind() == PipelineDecision.Kind.BLOCK
                    ? Status.BLOCKED : Status.SHORT_CIRCUITED);
            assertThat(json.writeValueAsString(events)).doesNotContain(PRIVATE, "DENIED");
        }
    }

    @Test void failureIsRethrownWithReverseErrorHooksClosedClassificationAndNoRawText() throws Exception {
        var pipeline = new AgentExecutionPipeline(bus, List.of(hook("one", 30, PipelineDecision.ALLOW),
                hook("two", 40, PipelineDecision.ALLOW)));
        var error = new IllegalArgumentException(PRIVATE);
        assertThatThrownBy(() -> pipeline.execute(context(), () -> { throw error; })).isSameAs(error);
        assertThat(calls).containsExactly("in-one", "in-two", "error-two", "error-one");
        assertThat(MDC.get("requestId")).isNull();
        var events = bus.recent(A, 100);
        assertThat(events.getLast().status()).isEqualTo(Status.FAILED);
        assertThat(events.stream().filter(e -> e.eventType() == EventType.TELEMETRY).findFirst().orElseThrow().metrics())
                .containsEntry("failure", Failure.VALIDATION).containsKey("durationMs");
        assertThat(json.writeValueAsString(events)).doesNotContain(PRIVATE);
    }

    @Test void failingSubscribersAreCountedPerOwnerWithoutDisruptingLaterObserversOrPipeline() {
        var seen = new AtomicInteger();
        var broken = bus.subscribe(e -> { throw new IllegalStateException(PRIVATE); });
        var good = bus.subscribe(e -> seen.incrementAndGet());
        var result = new AgentExecutionPipeline(bus, List.of()).execute(context(), () -> 42);
        assertThat(result.value()).isEqualTo(42);
        bus.publish(event(B, 1, Map.of()));
        assertThat(bus.stats().subscriberErrorCount()).isEqualTo(seen.get()).isEqualTo(bus.stats().publishedCount());
        assertThat(bus.stats(B).subscriberErrorCount()).isOne();
        assertThat(bus.stats(A).subscriberErrorCount()).isEqualTo(seen.get() - 1);
        assertThat(bus.stats().retainedOwners()).isEqualTo(2);
        broken.close(); broken.close(); good.close();
        assertThat(bus.stats().subscriberCount()).isZero();
    }

    @Test void eventSchemaRejectsUntrustedLabelsAndCopiesOnlySafeScalars() throws Exception {
        var source = new HashMap<String,Object>();
        source.put("message", PRIVATE); source.put("requestBody", PRIVATE); source.put("prompt", PRIVATE);
        source.put("durationMs", PRIVATE); source.put("policy", PRIVATE); source.put("failure", Map.of("text", PRIVATE));
        source.put("count", 8); source.put("latencyMs", Double.NaN); source.put("applied", true);
        var safe = event(A, 2, source);
        source.clear();
        assertThat(safe.metrics()).isEqualTo(Map.of("count", 8L, "applied", true));
        assertThatThrownBy(() -> safe.metrics().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThat(json.writeValueAsString(safe)).doesNotContain(PRIVATE, "message", "prompt");
        assertThatThrownBy(() -> event("../", 1, Map.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PipelineContext(A, PRIVATE, TRACE, Workspace.CHAT, Stage.TRACE))
                .isInstanceOf(IllegalArgumentException.class).hasMessageNotContaining(PRIVATE);
    }

    @Test void concurrentPublishMaintainsBoundedIsolatedRingsAndExactCounts() throws Exception {
        var observers = new AtomicInteger();
        bus.subscribe(e -> observers.incrementAndGet());
        try (var pool = Executors.newFixedThreadPool(8)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 8; i++) futures.add(pool.submit(() -> {
                for (int k = 0; k < 80; k++) bus.publish(event(A, k, Map.of()));
            }));
            for (var future : futures) future.get(10, TimeUnit.SECONDS);
        }
        bus.publish(event(B, 1, Map.of()));
        bus.publish(event(A, 1000, Map.of()));
        assertThat(bus.recent(A, 999)).hasSize(256).allMatch(e -> A.equals(e.ownerId()));
        assertThat(bus.recent(A, 1).getFirst().timestampMs()).isEqualTo(1000);
        assertThat(bus.recent(B, 300)).hasSize(1);
        assertThat(bus.stats()).isEqualTo(new AgentEventBus.EventBusStats(642, 1, 0, 2));
        assertThat(observers).hasValue(642);
    }

    @Test void architectureRequiresLoginEvenInDevelopmentAndExposesOnlyCurrentOwnerCounts() throws Exception {
        var registry = new AccountStorageRegistry(root, 4096, false);
        var trace = new TaskTraceStore(json, root, clock);
        trace.setStorageRegistry(registry, 2000); trace.setEventBus(bus);
        trace.completeTaskTrace(B, TRACE, "FAILED");
        var controller = new ArchitectureController(new AgentExecutionPipeline(bus, List.of()), bus, registry);
        String url = "/api/ai/architecture/status";
        MockMvcBuilders.standaloneSetup(controller).build().perform(get(url).contextPath("/api")).andExpect(status().isUnauthorized());
        MockMvcBuilders.standaloneSetup(controller).addFilters(new InternalApiTokenFilter("")).build()
                .perform(get(url).contextPath("/api")).andExpect(status().isUnauthorized());
        String fixture = "arch-test";
        var mvc = MockMvcBuilders.standaloneSetup(controller).addFilters(new InternalApiTokenFilter(fixture)).build();
        mvc.perform(get(url).contextPath("/api")).andExpect(status().isUnauthorized());
        for (String id : List.of(A, B)) {
            var response = mvc.perform(get(url).contextPath("/api").param("ownerId", B)
                    .header("X-Internal-Token", fixture).header("X-User-Id", id).header("X-User-Role", "user"))
                    .andExpect(status().isOk()).andReturn().getResponse();
            assertThat(response.getHeader("Cache-Control")).contains("no-store");
            String text = response.getContentAsString();
            assertThat(text).doesNotContain(A, B, TRACE, PRIVATE, fixture, root.getFileName().toString(), "traceId", "ownerId");
            var body = json.readTree(text);
            assertThat(body.path("schemaVersion").asText()).isEqualTo("yangbin-arch-v2");
            assertThat(body.path("interceptors")).extracting(node -> node.path("order").asInt()).containsExactly(10, 20, 90);
            assertThat(body.at("/eventBus/publishedCount").asInt(-1)).isEqualTo(id.equals(B) ? 1 : 0);
            assertThat(body.at("/eventBus/retainedOwners").asInt(-1)).isEqualTo(id.equals(B) ? 1 : 0);
            assertThat(body.at("/storage/loadedFrames").asInt(-1)).isEqualTo(id.equals(B) ? 1 : 0);
            assertThat(body.at("/capabilities/fsync").asBoolean(true)).isFalse();
        }
    }

    private ModelGovernance.Event event(int n) {
        String id = String.format(Locale.ROOT, "%032x", n);
        return new ModelGovernance.Event(id, REQUEST, "test", "fixture", "SUCCEEDED", 1000 + n,
                1, 1, null, null, 1, "UNKNOWN");
    }
    private TaskTraceStore.TraceQuery page(int offset) { return new TaskTraceStore.TraceQuery(null,null,null,null,null,null,200,offset); }

    @Test void legacyOnlyIsReadOnlyThenMigratedBeforeMirrorRotationAndDeepPagesSurviveRestart() throws Exception {
        Path legacy = root.resolve(A).resolve("traces.jsonl");
        Files.createDirectories(legacy.getParent());
        Files.writeString(legacy, json.writeValueAsString(Map.of("ownerId", A, "traceId", TRACE, "taskType", PRIVATE,
                "provider", PRIVATE, "status", "FAILED", "startedAt", 1, "durationMs", 5)) + "\n");
        var traces = new TaskTraceStore(json, root, clock);
        assertThat(traces.listTraces(A, null, 200)).hasSize(1);
        assertThat(traces.getTrace(A, TRACE).taskType()).isEqualTo("model_call");
        var wal = root.resolve(A).resolve("wal/traces");
        assertThat(wal).doesNotExist();
        traces.setEventBus(bus);
        for (int n = 1; n <= 215; n++) traces.completeTrace(A, event(n), PRIVATE, "flash", null);
        assertThat(traces.listTraces(A, null, 999)).hasSize(200);
        assertThat(traces.flywheelTraces(A)).hasSize(200);
        assertThat(Files.readAllLines(legacy)).hasSize(200);
        assertThat(traces.queryTraces(A, page(200)).items()).hasSize(16);
        assertThat(bus.stats(A).publishedCount()).isEqualTo(215);
        assertThat(json.writeValueAsString(bus.recent(A, 256))).doesNotContain(PRIVATE);
        assertThat(Files.readString(wal.resolve("snapshot.json"))).doesNotContain(PRIVATE);
        assertThat(Files.readString(wal.resolve("seg-000001.wal"))).doesNotContain(PRIVATE);
        assertThat(Files.readString(legacy)).doesNotContain(PRIVATE);
        Files.delete(legacy); // Deliberately restart without the compatibility projection.
        var restarted = new TaskTraceStore(json, root, clock);
        assertThat(restarted.queryTraces(A, page(0)).totalMatched()).isEqualTo(216);
        assertThat(restarted.getTrace(A, TRACE).status()).isEqualTo("FAILED");
        assertThat(restarted.listTraces(B, null, 200)).isEmpty();
        restarted.completeTrace(A, event(2), "work", "pro", null);
        assertThat(restarted.queryTraces(A, page(0)).totalMatched()).isEqualTo(216);
        assertThat(restarted.getTrace(A, event(2).traceId()).taskType()).isEqualTo("work");
    }

    @Test void springWiresDefaultInterceptorsAndRespectsConfiguredOwnerRetention() {
        try (var ctx = new AnnotationConfigApplicationContext()) {
            ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("fixture", Map.of(
                    "app.governance.dir", root.toString(), "app.governance.trace-max-retained", "3",
                    "app.storage.wal.fsync", "false", "app.runtime.events-per-owner", "2")));
            ctx.registerBean(ObjectMapper.class, () -> json);
            ctx.register(AgentEventBus.class, AccountStorageRegistry.class, TaskTraceStore.class,
                    AgentExecutionPipeline.class, ArchitectureController.class);
            ctx.refresh();
            var trace = ctx.getBean(TaskTraceStore.class);
            for (int i = 0; i < 5; i++) trace.completeTrace(A, event(i), "coding", null, null);
            assertThat(trace.queryTraces(A, page(0)).totalMatched()).isEqualTo(3);
            assertThat(ctx.getBean(AgentEventBus.class).recent(A, 5)).hasSize(2);
            assertThat(ctx.getBean(AccountStorageRegistry.class).health(A).loadedFrames()).isEqualTo(5);
            assertThat(ctx.getBean(AgentExecutionPipeline.class).interceptors()).hasSize(3);
        }
    }

    @Test void optionalRoutingPipelineRecordsDecisionAndHonorsPolicyBeforeCallingRouter() throws Exception {
        var properties = new RouterProperties();
        properties.setEnabled(true); properties.setShadowOnly(true);
        var client = mock(SmartRouterClient.class);
        var router = new SmartRouterService(properties, client, null, clock);
        router.setPipeline(new AgentExecutionPipeline(bus, List.of(), Optional.of(ctx -> PipelineDecision.block(PRIVATE, "DENY"))));
        try (var ignored = UserContext.open(new UserContext.User(A, "user")); var mdc = MDC.putCloseable("requestId", REQUEST)) {
            assertThatThrownBy(() -> router.route(PRIVATE, "work", null, null)).isInstanceOf(IllegalStateException.class)
                    .hasMessageNotContaining(PRIVATE);
            verifyNoInteractions(client);
            var cached = new SmartRouterService.RouteOutcome(null, null);
            router.setPipeline(new AgentExecutionPipeline(bus, List.of(), Optional.of(ctx -> PipelineDecision.shortCircuit("cached", cached))));
            assertThat(router.route(PRIVATE, "work", null, null)).isSameAs(cached);
            verifyNoInteractions(client);
            router.setPipeline(new AgentExecutionPipeline(bus, List.of()));
            when(client.route(PRIVATE, "balanced")).thenReturn(new SmartRouterClient.Response("general_chat_qa", "local", "local",
                    "local", .8, .8, 2, "balanced", 0, false, Map.of(), null));
            assertThat(router.route(PRIVATE, "work", null, null).decision().shadowOnly()).isTrue();
            assertThat(bus.recent(A, 100)).anyMatch(e -> e.eventType() == EventType.ROUTE_DECISION
                    && e.workspace() == Workspace.WORK && e.requestId().equals(REQUEST));
        }
    }

    @Test void aValidButStaleCompatibilityMirrorDoesNotResurrectACorruptWalFrame() throws Exception {
        var traces = new TaskTraceStore(json, root, clock);
        traces.completeTaskTrace(A, REQUEST, "SUCCEEDED");
        traces.completeTaskTrace(A, TRACE, "FAILED");
        Path segment = root.resolve(A).resolve("wal/traces/seg-000001.wal");
        byte[] data = Files.readAllBytes(segment);
        data[data.length - 2] ^= 1;
        Files.write(segment, data);
        var registry = new AccountStorageRegistry(root, 4096, true);
        var restarted = new TaskTraceStore(json, root, clock);
        restarted.setStorageRegistry(registry, 2000);
        assertThat(registry.health(A).corruptFramesSkipped()).isOne();
        assertThat(restarted.listTraces(A, null, 20)).extracting(TaskTraceStore.TraceRecord::traceId).containsExactly(REQUEST);
        assertThatThrownBy(() -> restarted.getTrace(A, TRACE)).isInstanceOf(IllegalArgumentException.class);
        registry.compact(A, "traces");
        Path export = root.resolve("current.json");
        assertThat(registry.exportConsistentSnapshot(A, "traces", export)).hasSize(64);
        assertThat(json.readTree(export.toFile()).size()).isOne();
    }

    @Test void aFailingBeforeHookUnwindsOnceAndCannotHideThePrimaryException() {
        var primary = new IllegalStateException(PRIVATE);
        var cleanup = new IllegalArgumentException("cleanup");
        ExecutionInterceptor broken = new ExecutionInterceptor() {
            public String id() { return PRIVATE; }
            public int order() { return 55; }
            public PipelineDecision before(PipelineContext ctx) { calls.add("entered"); throw primary; }
            public void onError(PipelineContext ctx, Throwable error) { calls.add("unwind"); throw cleanup; }
        };
        var pipeline = new AgentExecutionPipeline(bus, List.of(hook("outer", 30, PipelineDecision.ALLOW), broken));
        assertThatThrownBy(() -> pipeline.execute(context(), () -> 0)).isSameAs(primary);
        assertThat(primary.getSuppressed()).containsExactly(cleanup);
        assertThat(calls).containsExactly("in-outer", "entered", "unwind", "error-outer");
        assertThat(MDC.get("traceId")).isNull();
        var controller = new ArchitectureController(pipeline, bus, new AccountStorageRegistry(root, 4096, false));
        try (var ignored = UserContext.open(new UserContext.User(A, "user"))) {
            assertThat(controller.status().getBody().toString()).doesNotContain(PRIVATE).contains("extension-");
        }
    }
}
