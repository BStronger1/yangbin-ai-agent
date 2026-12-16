package com.yangbin.yangbinaiagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.config.InternalApiTokenFilter;
import com.yangbin.yangbinaiagent.controller.WorkDagController;
import com.yangbin.yangbinaiagent.rag.CitationVerifier;
import com.yangbin.yangbinaiagent.security.UserContext;
import com.yangbin.yangbinaiagent.work.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Real bounded DAG workers, actual controller Flux and MVC codecs; all roles are offline fixtures. */
class WorkDagStreamingAndExportTest {
    private static final String A = "a".repeat(32), B = "b".repeat(32), TOKEN = "wave12-local-fixture-token";
    private static final String BASE = "/api/ai/work/dag/runs";
    private static final String TABLE = "| Model | Latency (ms) |\n|---|---:|\n| Alpha | 42.3 |\n| Beta | 58.6 |\n";
    private static final String GOOD = "Alpha Latency 42.3 ms[资料1].";
    private static final String BAD = "Alpha Latency 58.6 ms[资料1].";
    private static final Set<String> TERMINAL = Set.of("SUCCEEDED", "PARTIAL_FAILED", "FAILED", "CANCELLED");
    @TempDir Path directory;
    private final ObjectMapper json = new ObjectMapper();
    private final List<Disposable> subscriptions = new ArrayList<>();
    private final List<CountDownLatch> releases = new ArrayList<>();
    private WorkDagOrchestrator engine;
    private Path workDirectory;
    private WorkDagController api;
    private MockMvc mvc;

    @BeforeEach void setup() throws Exception { install(context -> new WorkDagExecutor.Result("本地任务完成")); }
    @AfterEach void cleanup() {
        releases.forEach(CountDownLatch::countDown);
        subscriptions.forEach(Disposable::dispose);
        if (engine != null) engine.close();
    }
    private void install(WorkDagExecutor executor) throws Exception {
        if (engine != null) engine.close();
        workDirectory = directory.resolve(UUID.randomUUID().toString());
        engine = new WorkDagOrchestrator(json, workDirectory, executor, new CitationVerifier(), null);
        api = new WorkDagController(engine);
        mvc = MockMvcBuilders.standaloneSetup(api).addFilters(new InternalApiTokenFilter(TOKEN)).build();
    }
    private static UserContext.Scope login(String owner) { return UserContext.open(new UserContext.User(owner, "user")); }
    private CountDownLatch gate() { var latch = new CountDownLatch(1); releases.add(latch); return latch; }
    private static void waitGate(CountDownLatch latch) throws InterruptedException {
        if (!latch.await(8, TimeUnit.SECONDS)) throw new IllegalStateException("Offline test gate timed out");
    }
    @FunctionalInterface private interface Condition { boolean get() throws Exception; }
    private static void until(Condition condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (!condition.get()) {
            if (System.nanoTime() > deadline) throw new AssertionError("Offline DAG did not reach the expected observable state");
            Thread.sleep(5);
        }
    }
    private static WorkDagNode node(String id, String role, String... dependencies) { return new WorkDagNode(id, role, List.of(dependencies)); }
    private static WorkDagPlan graph(WorkDagNode... nodes) { return new WorkDagPlan(List.of(nodes)); }
    private WorkDagRun submit(WorkDagPlan plan) throws Exception { return engine.submit(A, UUID.randomUUID().toString(), "整理本地证据", plan); }
    private WorkDagRun settled(String id) throws Exception {
        until(() -> { var run = engine.get(A, id); return TERMINAL.contains(run.status()) && run.activeNodeCount() == 0; });
        return engine.get(A, id);
    }
    private static WorkDagOrchestrator.DagState state(ServerSentEvent<Object> event) {
        return (WorkDagOrchestrator.DagState) event.data();
    }
    private static List<WorkDagOrchestrator.DagState> states(List<ServerSentEvent<Object>> events) {
        return events.stream().filter(event -> "dag_state".equals(event.event())).map(WorkDagStreamingAndExportTest::state).toList();
    }
    private static void increasing(List<WorkDagOrchestrator.DagState> states) {
        assertThat(states).isNotEmpty();
        long previous = -1;
        for (var state : states) {
            assertThat(state.seq()).as("Monotonic authoritative event sequence").isGreaterThan(previous);
            assertThat(state.run().seq()).isEqualTo(state.seq());
            previous = state.seq();
        }
    }
    private MockHttpServletRequestBuilder auth(MockHttpServletRequestBuilder request, String owner) {
        return request.contextPath("/api").header("X-Internal-Token", TOKEN).header("X-User-Id", owner).header("X-User-Role", "user");
    }

    @Test void realParallelDagPublishesImmediateSnapshotsEveryTransitionQualityAndDone() throws Exception {
        var plannerRelease = gate(); var branchRelease = gate(); var entered = new CountDownLatch(2);
        var active = new AtomicInteger(); var peak = new AtomicInteger();
        install(context -> {
            if (context.node().role().equals("planner")) waitGate(plannerRelease);
            if (Set.of("researcher", "analyst").contains(context.node().role())) {
                peak.accumulateAndGet(active.incrementAndGet(), Math::max); entered.countDown();
                try { waitGate(branchRelease); } finally { active.decrementAndGet(); }
            }
            if (context.node().role().equals("researcher"))
                return new WorkDagExecutor.Result("资料已检索", List.of(new CitationVerifier.EvidenceChunk("source-1", "离线延迟表.md", TABLE, "table", 2)));
            return new WorkDagExecutor.Result(context.node().role().equals("synthesizer") ? GOOD : "本地结构分析");
        });
        try (var ignored = login(A)) {
            String id = submit(WorkDagPlan.standard()).runId();
            var events = new CopyOnWriteArrayList<ServerSentEvent<Object>>();
            var completed = api.events(id).doOnNext(events::add).collectList().toFuture();
            until(() -> !events.isEmpty());
            assertThat(events.getFirst().event()).isEqualTo("dag_state");
            assertThat(state(events.getFirst()).run().runId()).isEqualTo(id);
            assertThat(state(events.getFirst()).run().status()).isEqualTo("RUNNING");
            plannerRelease.countDown(); assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            until(() -> states(events).stream().anyMatch(value -> value.run().nodes().stream().filter(n -> n.status().equals("RUNNING")).count() == 2));
            assertThat(completed).isNotDone(); assertThat(peak).hasValue(2);
            branchRelease.countDown();
            var all = completed.get(8, TimeUnit.SECONDS);
            assertThat(all.getLast().event()).isEqualTo("done"); assertThat(all.getLast().data()).isEqualTo("[DONE]");
            assertThat(all.stream().filter(event -> "done".equals(event.event()))).hasSize(1);
            var snapshots = states(all); increasing(snapshots); assertThat(snapshots.size()).isGreaterThan(8);
            var terminal = snapshots.getLast();
            assertThat(terminal.terminal()).isTrue(); assertThat(terminal.run().status()).isEqualTo("SUCCEEDED");
            assertThat(terminal.run().result()).isEqualTo(GOOD); assertThat(terminal.run().verification().faithfulnessScore()).isEqualTo(1.0);
            assertThat(snapshots).anyMatch(value -> value.run().verification() != null && !value.terminal());
            assertThat(terminal.run().nodes()).anyMatch(n -> n.role().equals("reviser") && n.status().equals("SKIPPED"));
            // Earlier frames are immutable snapshots, not aliases to the final mutable run.
            assertThat(snapshots.getFirst().run().nodes()).anyMatch(n -> n.status().equals("PENDING"));
            until(() -> api.activeEventSubscriptions() == 0 && engine.activeSubscriptionCount() == 0);
        }
    }

    @ParameterizedTest @ValueSource(strings = {"SUCCEEDED", "PARTIAL_FAILED", "CANCELLED"})
    void terminalSubscriptionEmitsOneLatestSnapshotAndDoneImmediately(String outcome) throws Exception {
        var entered = new CountDownLatch(1); var release = gate();
        install(context -> {
            entered.countDown(); waitGate(release);
            if (outcome.equals("PARTIAL_FAILED")) throw new IllegalStateException("offline role failure");
            return new WorkDagExecutor.Result("已完成");
        });
        try (var ignored = login(A)) {
            String id = submit(graph(node("p", "planner"))).runId(); assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            if (outcome.equals("CANCELLED")) api.cancel(id);
            release.countDown(); var run = settled(id); assertThat(run.status()).isEqualTo(outcome);
            var events = api.events(id).collectList().block(Duration.ofSeconds(2));
            assertThat(events).extracting(ServerSentEvent::event).containsExactly("dag_state", "done");
            assertThat(state(events.getFirst()).run()).isEqualTo(run); assertThat(state(events.getFirst()).terminal()).isTrue();
            assertThat(events.getLast().data()).isEqualTo("[DONE]");
            assertThat(api.activeEventSubscriptions()).isZero(); assertThat(engine.activeSubscriptionCount()).isZero();
        }
    }

    @Test void disconnectOnlyRemovesSubscriberWhileDagFinishesAndReconnectHasNewerSequence() throws Exception {
        var entered = new CountDownLatch(1); var release = gate(); var interrupted = new AtomicBoolean();
        install(context -> {
            entered.countDown();
            try { waitGate(release); } catch (InterruptedException error) { interrupted.set(true); throw error; }
            return new WorkDagExecutor.Result("断开后仍然完成的正文");
        });
        try (var ignored = login(A)) {
            String id = submit(graph(node("p", "planner"))).runId(); assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            var first = api.events(id).blockFirst(Duration.ofSeconds(2));
            until(() -> engine.activeSubscriptionCount() == 0 && api.activeEventSubscriptions() == 0);
            assertThat(engine.get(A, id).status()).isEqualTo("RUNNING"); assertThat(interrupted).isFalse();
            release.countDown(); var done = settled(id);
            var resumed = api.events(id).collectList().block(Duration.ofSeconds(2));
            assertThat(state(resumed.getFirst()).seq()).isGreaterThan(state(first).seq());
            assertThat(state(resumed.getFirst()).run()).isEqualTo(done);
            assertThat(done.result()).contains("断开后仍然完成"); assertThat(interrupted).isFalse();
        }
    }

    @Test void independentPermitBoundRejectsThirtyThirdAndReleasesOnDisconnectAndCompletion() throws Exception {
        var release = gate(); var entered = new CountDownLatch(1);
        install(context -> { entered.countDown(); waitGate(release); return new WorkDagExecutor.Result("完成"); });
        try (var ignored = login(A)) {
            String id = submit(graph(node("p", "planner"))).runId(); assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            // Merely obtaining cold Flux values must not retain any permit.
            for (int i = 0; i < 40; i++) api.events(id);
            assertThat(api.activeEventSubscriptions()).isZero();
            for (int i = 0; i < 32; i++) subscriptions.add(api.events(id).subscribe());
            assertThat(api.activeEventSubscriptions()).isEqualTo(32); assertThat(engine.activeSubscriptionCount()).isEqualTo(32);
            assertThatThrownBy(() -> api.events(id).blockFirst(Duration.ofSeconds(1)))
                    .isInstanceOfSatisfying(ResponseStatusException.class, error -> assertThat(error.getStatusCode().value()).isEqualTo(429));
            assertThat(api.activeEventSubscriptions()).isEqualTo(32);
            subscriptions.removeLast().dispose();
            until(() -> api.activeEventSubscriptions() == 31 && engine.activeSubscriptionCount() == 31);
            assertThat(api.events(id).blockFirst(Duration.ofSeconds(2)).event()).isEqualTo("dag_state");
            until(() -> api.activeEventSubscriptions() == 31 && engine.activeSubscriptionCount() == 31);
            release.countDown(); settled(id);
            until(() -> api.activeEventSubscriptions() == 0 && engine.activeSubscriptionCount() == 0);
        }
    }

    @Test void subscriptionCreationErrorReleasesPermitAndDoesNotPoisonLaterRequests() throws Exception {
        var mocked = mock(WorkDagOrchestrator.class); var controller = new WorkDagController(mocked);
        var run = reportFixture("RUNNING", null);
        when(mocked.get(A, run.runId())).thenReturn(run);
        when(mocked.events(A, run.runId())).thenReturn(Flux.error(new IOException("offline transport failure")));
        try (var ignored = login(A)) {
            for (int i = 0; i < 40; i++) {
                assertThatThrownBy(() -> controller.events(run.runId()).collectList().block(Duration.ofSeconds(1)))
                        .hasRootCauseInstanceOf(IOException.class);
                assertThat(controller.activeEventSubscriptions()).isZero();
            }
        }
    }

    @Test void thirtyThirdHttpEventRequestReturns429WithSseAcceptAndDoesNotLeakPermit() throws Exception {
        var release = gate(); var entered = new CountDownLatch(1);
        install(context -> { entered.countDown(); waitGate(release); return new WorkDagExecutor.Result("完成"); });
        try (var ignored = login(A)) {
            String id = submit(graph(node("p", "planner"))).runId(); assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            for (int i = 0; i < 32; i++) subscriptions.add(api.events(id).subscribe());
            assertThat(api.activeEventSubscriptions()).isEqualTo(32);
            var initial = mvc.perform(auth(get(BASE + "/" + id + "/events"), A).accept(MediaType.TEXT_EVENT_STREAM)).andReturn();
            var response = initial.getRequest().isAsyncStarted() ? mvc.perform(asyncDispatch(initial)).andReturn().getResponse() : initial.getResponse();
            assertThat(response.getStatus()).isEqualTo(429);
            assertThat(api.activeEventSubscriptions()).isEqualTo(32); assertThat(engine.activeSubscriptionCount()).isEqualTo(32);
            subscriptions.removeLast().dispose(); until(() -> api.activeEventSubscriptions() == 31);
            assertThat(api.events(id).blockFirst(Duration.ofSeconds(2)).event()).isEqualTo("dag_state");
            until(() -> api.activeEventSubscriptions() == 31);
            release.countDown(); settled(id); until(() -> api.activeEventSubscriptions() == 0 && engine.activeSubscriptionCount() == 0);
        }
    }

    @Test void thirtyTwoSlowConsumersCannotBlockDagWorkersOrRetainTerminalSubscriptions() throws Exception {
        var workRelease = gate(); var consumerRelease = gate(); var consumersEntered = new CountDownLatch(2);
        install(context -> { if (context.node().role().equals("planner")) waitGate(workRelease); return new WorkDagExecutor.Result("本地安全产出"); });
        try (var ignored = login(A)) {
            String id = submit(WorkDagPlan.standard()).runId();
            var completions = new ArrayList<CompletableFuture<List<ServerSentEvent<Object>>>>();
            for (int i = 0; i < 32; i++) {
                var first = new AtomicBoolean(true);
                completions.add(api.events(id).doOnNext(event -> {
                    if (first.compareAndSet(true, false)) {
                        consumersEntered.countDown();
                        try { waitGate(consumerRelease); } catch (InterruptedException error) { throw new IllegalStateException(error); }
                    }
                }).collectList().toFuture());
            }
            assertThat(consumersEntered.await(5, TimeUnit.SECONDS)).isTrue(); workRelease.countDown();
            assertThat(settled(id).status()).isEqualTo("SUCCEEDED");
            // Delivery threads are deliberately blocked; topology execution and terminal bus cleanup still finish.
            assertThat(engine.activeSubscriptionCount()).isZero(); assertThat(completions).noneMatch(CompletableFuture::isDone);
            consumerRelease.countDown();
            for (var completion : completions) {
                var events = completion.get(8, TimeUnit.SECONDS); increasing(states(events));
                assertThat(events.getLast().event()).isEqualTo("done");
            }
            until(() -> api.activeEventSubscriptions() == 0);
        }
    }

    @Test void closingEngineTerminatesStreamsAndReleasesPermitEvenForColdSubscriptionRace() throws Exception {
        var release = gate(); var entered = new CountDownLatch(1);
        install(context -> { entered.countDown(); waitGate(release); return new WorkDagExecutor.Result("unused"); });
        try (var ignored = login(A)) {
            String id = submit(graph(node("p", "planner"))).runId(); assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            var cold = api.events(id);
            var observed = new CopyOnWriteArrayList<ServerSentEvent<Object>>();
            var completed = api.events(id).doOnNext(observed::add).collectList().toFuture();
            until(() -> !observed.isEmpty()); assertThat(api.activeEventSubscriptions()).isEqualTo(1);
            engine.close();
            assertThatThrownBy(() -> completed.get(3, TimeUnit.SECONDS)).hasCauseInstanceOf(IllegalStateException.class);
            until(() -> api.activeEventSubscriptions() == 0 && engine.activeSubscriptionCount() == 0);
            assertThatThrownBy(() -> cold.blockFirst(Duration.ofSeconds(2))).isInstanceOf(IllegalStateException.class);
            assertThat(api.activeEventSubscriptions()).isZero(); assertThat(engine.activeSubscriptionCount()).isZero();
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void cancellationCheckpointFailureStillPublishesTerminalAndReleasesSubscriptions(boolean queuedOnly) throws Exception {
        var failWrites = new AtomicBoolean(); var entered = new CountDownLatch(1); var interrupted = new CountDownLatch(1);
        var blockersEntered = new CountDownLatch(2); var releaseBlockers = gate();
        var failingMapper = spy(new ObjectMapper());
        doAnswer(invocation -> {
            if (failWrites.get()) throw new IOException("Synthetic cancellation serialization failure");
            return invocation.callRealMethod();
        }).when(failingMapper).writeValueAsBytes(any());
        engine.close(); workDirectory = directory.resolve(UUID.randomUUID().toString());
        engine = new WorkDagOrchestrator(failingMapper, workDirectory, context -> {
            if (!context.ownerId().equals(A)) {
                blockersEntered.countDown(); waitGate(releaseBlockers); return new WorkDagExecutor.Result("独立占位任务完成");
            }
            entered.countDown();
            try { new CountDownLatch(1).await(); }
            catch (InterruptedException cancelled) { interrupted.countDown(); throw cancelled; }
            return new WorkDagExecutor.Result("unreachable");
        }, new CitationVerifier(), null);
        api = new WorkDagController(engine);
        try {
            if (queuedOnly) {
                for (String owner : List.of(B, "c".repeat(32))) try (var ignored = login(owner)) {
                    engine.submit(owner, UUID.randomUUID().toString(), "独立阻塞任务", graph(node("p", "planner")));
                }
                assertThat(blockersEntered.await(5, TimeUnit.SECONDS)).isTrue();
            }
            try (var ignored = login(A)) {
                String id = submit(graph(node("p", "planner"), node("a", "analyst", "p"))).runId();
                if (queuedOnly) assertThat(engine.get(A, id).nodes()).allMatch(n -> n.status().equals("PENDING"));
                else assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                var observed = new CopyOnWriteArrayList<ServerSentEvent<Object>>();
                var completed = api.events(id).doOnNext(observed::add).collectList().toFuture();
                until(() -> !observed.isEmpty()); failWrites.set(true);
                try { api.cancel(id); } catch (IOException expected) { /* Storage failure may propagate; lifecycle signals must still finish. */ }
                if (!queuedOnly) assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
                var events = completed.get(8, TimeUnit.SECONDS);
                var finalState = states(events).getLast();
                assertThat(finalState.terminal()).isTrue(); assertThat(finalState.run().status()).isEqualTo("CANCELLED");
                assertThat(finalState.run().activeNodeCount()).isZero();
                assertThat(finalState.run().nodes()).allMatch(n -> n.status().equals("CANCELLED"));
                assertThat(events.getLast().event()).isEqualTo("done"); assertThat(events.getLast().data()).isEqualTo("[DONE]");
                increasing(states(events));
                until(() -> api.activeEventSubscriptions() == 0 && engine.activeSubscriptionCount() == 0);
                if (queuedOnly) assertThat(entered.getCount()).isEqualTo(1);
            }
        } finally { failWrites.set(false); releaseBlockers.countDown(); }
    }

    @Test void failingParallelBranchDoesNotEmitDoneBeforeIndependentWorkerReallyStops() throws Exception {
        var researcherEntered = new CountDownLatch(1); var release = gate(); var fail = gate();
        install(context -> {
            if (context.node().role().equals("researcher")) { researcherEntered.countDown(); waitGate(release); return new WorkDagExecutor.Result("安全分支完成"); }
            waitGate(fail); throw new IllegalStateException("local fixture failure");
        });
        try (var ignored = login(A)) {
            String id = submit(graph(node("p", "planner"), node("r", "researcher"))).runId();
            assertThat(researcherEntered.await(5, TimeUnit.SECONDS)).isTrue();
            var events = new CopyOnWriteArrayList<ServerSentEvent<Object>>();
            var complete = api.events(id).doOnNext(events::add).collectList().toFuture(); fail.countDown();
            until(() -> states(events).stream().anyMatch(value -> value.run().status().equals("PARTIAL_FAILED")));
            assertThat(complete).isNotDone(); assertThat(events).noneMatch(event -> "done".equals(event.event()));
            assertThat(states(events)).noneMatch(WorkDagOrchestrator.DagState::terminal);
            release.countDown(); var all = complete.get(8, TimeUnit.SECONDS);
            assertThat(all.getLast().event()).isEqualTo("done");
            assertThat(states(all).getLast().run().nodes()).anyMatch(n -> n.id().equals("r") && n.status().equals("SUCCEEDED"));
            increasing(states(all));
        }
    }

    @Test void localRetryStartsWithHigherSequenceAndStreamsOnlyFailedNodeAndNewDownstreamWork() throws Exception {
        var retryEntered = new CountDownLatch(1); var retryRelease = gate(); var calls = new ConcurrentHashMap<String, AtomicInteger>();
        install(context -> {
            int attempt = calls.computeIfAbsent(context.node().id(), key -> new AtomicInteger()).incrementAndGet();
            if (context.node().id().equals("a") && attempt == 1) throw new IllegalStateException("local first-attempt failure");
            if (context.node().id().equals("a")) { retryEntered.countDown(); waitGate(retryRelease); }
            return new WorkDagExecutor.Result("已完成 " + context.node().id());
        });
        try (var ignored = login(A)) {
            String id = submit(graph(node("p", "planner"), node("a", "analyst", "p"), node("s", "synthesizer", "a"))).runId();
            var failed = settled(id); assertThat(failed.status()).isEqualTo("PARTIAL_FAILED");
            var previous = api.events(id).collectList().block(Duration.ofSeconds(2));
            var admitted = api.retry(id, "a"); assertThat(admitted.seq()).isGreaterThan(failed.seq());
            assertThat(admitted.status()).isEqualTo("RUNNING"); assertThat(retryEntered.await(5, TimeUnit.SECONDS)).isTrue();
            var events = new CopyOnWriteArrayList<ServerSentEvent<Object>>();
            var complete = api.events(id).doOnNext(events::add).collectList().toFuture();
            until(() -> !events.isEmpty());
            assertThat(state(events.getFirst()).seq()).isGreaterThan(state(previous.getFirst()).seq());
            retryRelease.countDown(); var all = complete.get(8, TimeUnit.SECONDS); increasing(states(all));
            var done = states(all).getLast().run(); assertThat(done.status()).isEqualTo("SUCCEEDED");
            assertThat(calls.get("p")).hasValue(1); assertThat(calls.get("a")).hasValue(2); assertThat(calls.get("s")).hasValue(1);
            assertThat(done.nodes()).anyMatch(n -> n.id().equals("a") && n.attempts() == 2);
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void checkpointRestorePreservesSequenceAndLegacyMissingSequenceRemainsRetryable(boolean legacy) throws Exception {
        install(context -> { throw new IllegalStateException("offline failure before restart"); });
        var release = gate(); var entered = new CountDownLatch(1);
        try (var ignored = login(A)) {
            String id = submit(graph(node("p", "planner"))).runId(); var saved = settled(id); engine.close();
            if (legacy) {
                Path checkpoint = workDirectory.resolve(A).resolve("dag").resolve(id + ".json");
                var content = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(Files.readString(checkpoint));
                content.remove("seq"); json.writeValue(checkpoint.toFile(), content);
            }
            engine = new WorkDagOrchestrator(json, workDirectory, context -> { entered.countDown(); waitGate(release); return new WorkDagExecutor.Result("恢复后的有效正文"); }, new CitationVerifier(), null);
            api = new WorkDagController(engine);
            var restored = engine.get(A, id); assertThat(restored.seq()).isEqualTo(legacy ? 0 : saved.seq());
            var first = api.events(id).collectList().block(Duration.ofSeconds(2));
            assertThat(first).extracting(ServerSentEvent::event).containsExactly("dag_state", "done");
            assertThat(state(first.getFirst()).seq()).isEqualTo(restored.seq());
            var admitted = api.retry(id, "p"); assertThat(admitted.seq()).isGreaterThan(restored.seq());
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            var complete = api.events(id).collectList().toFuture(); release.countDown();
            var events = complete.get(8, TimeUnit.SECONDS); increasing(states(events));
            assertThat(states(events).getLast().run().status()).isEqualTo("SUCCEEDED");
            assertThat(states(events).getLast().run().result()).isEqualTo("恢复后的有效正文");
        }
    }

    @Test void stateBusIsStrictlyOwnerAndRunScoped() throws Exception {
        var releaseA = gate(); var releaseB = gate();
        install(context -> { waitGate(context.ownerId().equals(A) ? releaseA : releaseB); return new WorkDagExecutor.Result("完成 " + context.ownerId()); });
        String idA; String idB;
        try (var ignored = login(A)) { idA = submit(graph(node("p", "planner"))).runId(); }
        try (var ignored = login(B)) { idB = engine.submit(B, "second-owner", "另一个本地任务", graph(node("p", "planner"))).runId(); }
        var eventsA = new CopyOnWriteArrayList<ServerSentEvent<Object>>(); var eventsB = new CopyOnWriteArrayList<ServerSentEvent<Object>>();
        CompletableFuture<List<ServerSentEvent<Object>>> doneA; CompletableFuture<List<ServerSentEvent<Object>>> doneB;
        try (var ignored = login(A)) { doneA = api.events(idA).doOnNext(eventsA::add).collectList().toFuture(); }
        try (var ignored = login(B)) {
            assertThatThrownBy(() -> api.events(idA).blockFirst(Duration.ofSeconds(1))).isInstanceOf(NoSuchElementException.class);
            doneB = api.events(idB).doOnNext(eventsB::add).collectList().toFuture();
        }
        releaseA.countDown(); doneA.get(8, TimeUnit.SECONDS);
        assertThat(doneB).isNotDone(); assertThat(eventsB).noneMatch(event -> "done".equals(event.event()));
        releaseB.countDown(); doneB.get(8, TimeUnit.SECONDS);
        assertThat(states(eventsA)).allMatch(value -> value.run().runId().equals(idA) && value.run().ownerId().equals(A));
        assertThat(states(eventsB)).allMatch(value -> value.run().runId().equals(idB) && value.run().ownerId().equals(B));
        until(() -> api.activeEventSubscriptions() == 0 && engine.activeSubscriptionCount() == 0);
    }

    @Test void httpEventsAndExportEnforceAuthenticationOwnerIsolationAndInvalidFormat() throws Exception {
        String id;
        try (var ignored = login(A)) { id = submit(graph(node("p", "planner"))).runId(); settled(id); }
        for (String endpoint : List.of("/events", "/export")) {
            mvc.perform(get(BASE + "/" + id + endpoint).contextPath("/api")).andExpect(status().isUnauthorized());
            mvc.perform(auth(get(BASE + "/" + id + endpoint), B)).andExpect(status().isNotFound());
            mvc.perform(auth(get(BASE + "/" + UUID.randomUUID() + endpoint), A)).andExpect(status().isNotFound());
        }
        var direct = MockMvcBuilders.standaloneSetup(api).build();
        direct.perform(get(BASE + "/" + id + "/events").contextPath("/api")).andExpect(status().isUnauthorized());
        direct.perform(get(BASE + "/" + id + "/export").contextPath("/api")).andExpect(status().isUnauthorized());
        for (String format : List.of("html", "pdf", "../../private", "Markdown"))
            mvc.perform(auth(get(BASE + "/" + id + "/export"), A).param("format", format)).andExpect(status().isBadRequest());
        assertThat(api.activeEventSubscriptions()).isZero(); assertThat(engine.activeSubscriptionCount()).isZero();
    }

    @Test void terminalHttpEventsHaveUtf8EncodingSnapshotAndDoneWireFrames() throws Exception {
        String id;
        try (var ignored = login(A)) { id = submit(graph(node("p", "planner"))).runId(); settled(id); }
        var initial = mvc.perform(auth(get(BASE + "/" + id + "/events"), A)).andExpect(request().asyncStarted()).andReturn();
        var response = mvc.perform(asyncDispatch(initial)).andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM)).andReturn().getResponse();
        assertThat(response.getContentType().toLowerCase(Locale.ROOT)).contains("charset=utf-8");
        String wire = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(wire).contains("event:dag_state", "event:done", "[DONE]", "本地任务完成", "\"seq\":", "\"terminal\":true");
        assertThat(wire.indexOf("event:dag_state")).isLessThan(wire.indexOf("event:done"));
        until(() -> api.activeEventSubscriptions() == 0 && engine.activeSubscriptionCount() == 0);
    }

    @Test void realRevisionPublishesInitialAndFinalQualityAndExportsActualUtf8MarkdownBytes() throws Exception {
        var firstGate = gate(); var revisionGate = gate(); var revisionEntered = new CountDownLatch(1);
        install(context -> switch (context.node().role()) {
            case "planner" -> { waitGate(firstGate); yield new WorkDagExecutor.Result("任务结构"); }
            case "researcher" -> new WorkDagExecutor.Result("材料就绪", List.of(new CitationVerifier.EvidenceChunk("raw-internal-id", "离线延迟表.md", TABLE, "table", 2)));
            case "synthesizer" -> new WorkDagExecutor.Result(BAD);
            case "reviser" -> { revisionEntered.countDown(); waitGate(revisionGate); yield new WorkDagExecutor.Result(GOOD); }
            default -> new WorkDagExecutor.Result("本地分析");
        });
        String id; WorkDagRun done;
        try (var ignored = login(A)) {
            id = submit(WorkDagPlan.standard()).runId();
            var events = new CopyOnWriteArrayList<ServerSentEvent<Object>>();
            var complete = api.events(id).doOnNext(events::add).collectList().toFuture(); firstGate.countDown();
            assertThat(revisionEntered.await(5, TimeUnit.SECONDS)).isTrue();
            until(() -> states(events).stream().anyMatch(value -> value.run().revisionTriggered() && value.run().initialVerification() != null));
            assertThat(states(events)).anyMatch(value -> value.run().verification() != null && value.run().verification().faithfulnessScore() == 0);
            revisionGate.countDown(); var all = complete.get(8, TimeUnit.SECONDS); done = states(all).getLast().run();
            assertThat(done.result()).isEqualTo(GOOD); assertThat(done.initialVerification().faithfulnessScore()).isZero();
            assertThat(done.verification().faithfulnessScore()).isEqualTo(1.0); assertThat(done.revisionTriggered()).isTrue();
            increasing(states(all));
        }
        var response = mvc.perform(auth(get(BASE + "/" + id + "/export"), A)).andExpect(status().isOk()).andReturn().getResponse();
        assertThat(response.getContentType().toLowerCase(Locale.ROOT)).contains("text/markdown", "charset=utf-8");
        assertThat(response.getHeader(HttpHeaders.CONTENT_DISPOSITION)).startsWith("attachment;").contains(".md").doesNotContain("\r", "\n", "..", A);
        byte[] bytes = response.getContentAsByteArray(); String markdown = new String(bytes, StandardCharsets.UTF_8);
        assertThat(bytes).isEqualTo(markdown.getBytes(StandardCharsets.UTF_8));
        assertReportSections(markdown);
        assertThat(markdown).contains(GOOD, "SUCCEEDED", "faithfulnessScore", "citedSentenceCount", "supportedSentenceCount", "首轮", "最终", "表格错绑", "离线延迟表.md", "table");
        assertThat(markdown).contains("| 首轮 | 0.0000 | 1 | 0 | 1 | 0 | 1 |", "| 最终 | 1.0000 | 1 | 1 | 0 | 0 | 0 |")
                .containsPattern("\\| researcher \\| researcher \\| SUCCEEDED \\| 1 \\| \\d+ \\|");
        assertThat(markdown).doesNotContain(A, "raw-internal-id");
        assertThat(markdown).isEqualTo(WorkDagMarkdownExporter.render(done));
        var explicit = mvc.perform(auth(get(BASE + "/" + id + "/export"), A).param("format", "markdown")).andExpect(status().isOk()).andReturn().getResponse();
        assertThat(explicit.getContentAsByteArray()).isEqualTo(bytes);
    }

    @Test void exportUsesLatestSuccessfulRevisionAndRedactsEveryDynamicSection() {
        String secret = "sk-wave12-synthetic-private-key-123456789";
        String sensitive = " ownerId=" + A + " API_KEY=" + secret + " password=synthetic-password-XYZ "
                + "C:\\internal\\private\\vault.md /srv/private/credentials.json \\\\server\\private\\secret.txt "
                + "Bearer synthetic-bearer-token-XYZ Authorization: Bearer synthetic-auth-payload-XYZ "
                + "Authorization: Basic dXNlcjpwYXNz aUtHoRiZaTiOn: bEaReR synthetic-mixed-auth-XYZ "
                + "/内部/密钥目录/配置.json other-account " + B + " password=-----BEGIN PRIVATE KEY-----\n"
                + "synthetic-private-key-body-XYZ\n-----END PRIVATE KEY-----";
        var research = new CitationVerifier.EvidenceChunk("raw-secret-id-" + A, "离线资料 " + sensitive, "never-export-evidence-content-XYZ " + sensitive, "table " + sensitive, 7);
        var forbiddenEvidence = new CitationVerifier.EvidenceChunk("analyst-id", "not-researcher-appendix-XYZ", "not-researcher-body-XYZ");
        var nodes = List.of(
                new WorkDagRun.NodeSnapshot("researcher", "researcher", List.of(), "SUCCEEDED", 1000, 25, 1, "内部检索过程 " + sensitive, null, List.of(research)),
                new WorkDagRun.NodeSnapshot("analyst", "analyst", List.of(), "SUCCEEDED", 1000, 25, 1, "分析过程 " + sensitive, null, List.of(forbiddenEvidence)),
                new WorkDagRun.NodeSnapshot("synthesizer", "synthesizer", List.of("researcher"), "SUCCEEDED", 1025, 20, 1, "OUTDATED-DRAFT-XYZ " + sensitive, null, List.of()),
                new WorkDagRun.NodeSnapshot("reviser", "reviser", List.of("synthesizer"), "SUCCEEDED", 1045, 10, 1, "最新有效修订正文 " + sensitive, "内部错误 " + sensitive, List.of()));
        var span = new CitationVerifier.EvidenceSpan("质检句 " + sensitive, List.of("raw-secret-id-" + A), 0.0, false, 0, 2, List.of("99 ms"), List.of("wrong-row " + sensitive));
        var first = new CitationVerifier.Report(List.of("[资料99] " + sensitive), List.of("未支撑句 " + sensitive), 0, 2, 0, List.of(span));
        var last = new CitationVerifier.Report(List.of(), List.of(), 1, 2, 2, List.of());
        var run = new WorkDagRun("00000000-0000-0000-0000-000000000012", "request-" + A, A, "prompt " + sensitive,
                WorkDagPlan.standard(), "SUCCEEDED", nodes, 1000, 55, 80, last, first, true, "stale-run-result-XYZ " + sensitive, List.of(research, forbiddenEvidence), 0);
        String markdown = WorkDagMarkdownExporter.render(run);
        assertReportSections(markdown);
        assertThat(markdown).contains("最新有效修订正文", "faithfulnessScore", "首轮", "最终", "表格错绑", "55", "80", "25");
        assertThat(markdown).doesNotContain("OUTDATED-DRAFT-XYZ", "stale-run-result-XYZ", "never-export-evidence-content-XYZ", "not-researcher-appendix-XYZ", "not-researcher-body-XYZ");
        assertThat(markdown).doesNotContain(A, "ownerId", secret, "synthetic-password-XYZ", "synthetic-bearer-token-XYZ", "C:\\internal", "/srv/private", "\\\\server", "raw-secret-id");
        assertThat(markdown).doesNotContain("synthetic-auth-payload-XYZ", "dXNlcjpwYXNz", "synthetic-mixed-auth-XYZ");
        assertThat(markdown).doesNotContain(B, "/内部/密钥目录/配置.json", "synthetic-private-key-body-XYZ", "BEGIN PRIVATE KEY", "END PRIVATE KEY");
        assertThat(WorkDagMarkdownExporter.render(run)).isEqualTo(markdown);
    }

    @Test void appendixCitationNumbersFollowVerifierAncestryInsteadOfUnrelatedGlobalEvidence() throws Exception {
        var unrelated = new CitationVerifier.EvidenceChunk("analyst-only", "无关分析来源不得进入附录", "unrelated private analysis");
        var cited = new CitationVerifier.EvidenceChunk("private-research-id", "真实受检资料.md", TABLE, "table", 3);
        install(context -> switch (context.node().role()) {
            case "analyst" -> new WorkDagExecutor.Result("独立分析", List.of(unrelated));
            case "researcher" -> new WorkDagExecutor.Result("检索完成", List.of(cited));
            case "synthesizer" -> new WorkDagExecutor.Result(GOOD);
            default -> throw new IllegalStateException("Verifier must execute deterministic code only");
        });
        try (var ignored = login(A)) {
            var plan = graph(node("a", "analyst"), node("r", "researcher"), node("s", "synthesizer", "r"), node("v", "verifier", "s"));
            var run = settled(submit(plan).runId());
            assertThat(run.evidence()).containsExactly(unrelated, cited);
            assertThat(run.verification().faithfulnessScore()).isEqualTo(1.0);
            String markdown = WorkDagMarkdownExporter.render(run);
            assertThat(markdown).contains(GOOD, "| [资料1] | 真实受检资料.md | 3 | table |");
            assertThat(markdown).doesNotContain("[资料2]", "无关分析来源不得进入附录", "analyst-only", "private-research-id");
        }
    }

    @ParameterizedTest @ValueSource(strings = {"RUNNING", "PARTIAL_FAILED", "FAILED", "CANCELLED"})
    void incompleteReportStatesCurrentStatusAndNeverInventsQualityCertificate(String status) {
        String markdown = WorkDagMarkdownExporter.render(reportFixture(status, null));
        assertReportSections(markdown); assertThat(markdown.replace("\\_", "_")).contains(status).doesNotContain("SUCCEEDED", "faithfulnessScore | 1", "已全部完成");
        assertThat(markdown).containsAnyOf("尚未", "未产出", "暂无");
        String partial = WorkDagMarkdownExporter.render(reportFixture(status, "已保存的部分正文"));
        assertThat(partial.replace("\\_", "_")).contains("已保存的部分正文", status).containsAnyOf("阶段", "未完成", "当前", "部分");
    }

    private static WorkDagRun reportFixture(String status, String output) {
        var nodes = List.of(new WorkDagRun.NodeSnapshot("planner", "planner", List.of(), status.equals("RUNNING") ? "RUNNING" : "FAILED", 1000, 50, 1, output, null, List.of()));
        return new WorkDagRun("00000000-0000-0000-0000-000000000012", "export-fixture", A, "原始内部任务", graph(node("planner", "planner")), status,
                nodes, 1000, 50, 50, null, null, false, output, List.of(), status.equals("RUNNING") ? 1 : 0);
    }
    private static void assertReportSections(String markdown) {
        assertThat(markdown).startsWith("# Work DAG 报告").contains("## 运行概览", "## 报告正文", "## 引用质检报告", "## 引用资料附录", "## 多角色节点执行账本");
        assertThat(markdown).contains("耗时", "并行", "ms", "口径");
    }
}
