package com.yangbin.yangbinaiagent.work;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.governance.TaskTraceStore;
import com.yangbin.yangbinaiagent.rag.CitationVerifier;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.*;

/** Scheduler resource and failure-frontier regressions, all using local in-memory roles. */
class WorkDagLifecycleTest {
    @TempDir Path directory;
    final String owner = "a".repeat(32), second = "b".repeat(32), third = "c".repeat(32);
    UserContext.Scope login(String id) { return UserContext.open(new UserContext.User(id, "user")); }
    WorkDagOrchestrator engine(WorkDagExecutor executor) throws Exception {
        return new WorkDagOrchestrator(new ObjectMapper(), directory, executor, new CitationVerifier(), null);
    }
    WorkDagPlan roots(String... roles) {
        return new WorkDagPlan(java.util.Arrays.stream(roles).map(role -> new WorkDagNode(role, role, List.of())).toList());
    }
    WorkDagRun submit(WorkDagOrchestrator engine, String id, WorkDagPlan plan) throws Exception {
        return engine.submit(id, UUID.randomUUID().toString(), "bounded local task", plan);
    }
    WorkDagRun await(WorkDagOrchestrator engine, String id, String run, Predicate<WorkDagRun> predicate) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (System.nanoTime() < deadline) {
            WorkDagRun value = engine.get(id, run);
            if (predicate.test(value)) return value;
            Thread.sleep(10);
        }
        throw new AssertionError("DAG did not settle");
    }

    @Test void failureStillCompletesIndependentPendingRootsBeforeLocalRetry() throws Exception {
        var counts = new ConcurrentHashMap<String, AtomicInteger>(); var both = new CountDownLatch(2);
        try (var engine = engine(context -> {
            String role = context.node().role(); int count = counts.computeIfAbsent(role, key -> new AtomicInteger()).incrementAndGet();
            if (count == 1 && !role.equals("analyst")) { both.countDown(); assertThat(both.await(5, TimeUnit.SECONDS)).isTrue(); }
            if (role.equals("planner") && count == 1) throw new IllegalStateException("fixture");
            return new WorkDagExecutor.Result(role);
        }); var ignored = login(owner)) {
            WorkDagRun run = submit(engine, owner, roots("planner", "researcher", "analyst"));
            await(engine, owner, run.runId(), value -> value.status().equals("PARTIAL_FAILED")
                    && value.nodes().stream().filter(node -> !node.role().equals("planner")).allMatch(node -> node.status().equals("SUCCEEDED")));
            engine.retry(owner, run.runId(), "planner");
            await(engine, owner, run.runId(), value -> value.status().equals("SUCCEEDED"));
            assertThat(counts.get("planner")).hasValue(2);
            assertThat(counts.get("researcher")).hasValue(1); assertThat(counts.get("analyst")).hasValue(1);
        }
    }

    @Test void cancellingQueuedNodesReleasesQueuedReservationsWithoutRunningThem() throws Exception {
        var entered = new CountDownLatch(2); var release = new CountDownLatch(1); var thirdCalls = new AtomicInteger();
        try (var engine = engine(context -> {
            if (!context.ownerId().equals(third)) { entered.countDown(); assertThat(release.await(5, TimeUnit.SECONDS)).isTrue(); }
            else thirdCalls.incrementAndGet();
            return new WorkDagExecutor.Result("done");
        })) {
            try (var ignored = login(owner)) { submit(engine, owner, roots("planner")); }
            try (var ignored = login(second)) { submit(engine, second, roots("planner")); }
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            try (var ignored = login(third)) {
                var queued = submit(engine, third, roots("planner", "analyst"));
                assertThat(engine.get(third, queued.runId()).nodes()).allMatch(node -> node.status().equals("PENDING"));
                engine.cancel(third, queued.runId());
                var replacement = submit(engine, third, roots("planner"));
                release.countDown();
                await(engine, third, replacement.runId(), value -> value.status().equals("SUCCEEDED"));
                assertThat(thirdCalls).hasValue(1);
                assertThat(engine.get(third, queued.runId()).nodes()).allMatch(node -> node.status().equals("CANCELLED"));
            }
        } finally { release.countDown(); }
    }

    @Test void failedOrCancelledGraphRetainsOwnerCapacityUntilRunningCallableActuallyStops() throws Exception {
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1); var sawInterrupt = new CountDownLatch(1);
        try (var engine = engine(context -> {
            if (context.node().role().equals("researcher")) {
                entered.countDown();
                boolean done = false;
                while (!done) try { done = release.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException ignored) { sawInterrupt.countDown(); }
            } else { assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue(); throw new IllegalStateException("fixture"); }
            return new WorkDagExecutor.Result("done");
        }); var ignored = login(owner)) {
            var run = submit(engine, owner, roots("planner", "researcher"));
            await(engine, owner, run.runId(), value -> value.status().equals("PARTIAL_FAILED"));
            assertThatThrownBy(() -> submit(engine, owner, roots("analyst"))).isInstanceOf(IllegalStateException.class);
            engine.cancel(owner, run.runId()); assertThat(sawInterrupt.await(5, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> submit(engine, owner, roots("analyst"))).isInstanceOf(IllegalStateException.class);
            release.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5); WorkDagRun replacement = null;
            while (replacement == null && System.nanoTime() < deadline) {
                try { replacement = submit(engine, owner, roots("analyst")); }
                catch (IllegalStateException finishing) { Thread.sleep(10); }
            }
            assertThat(replacement).isNotNull();
        } finally { release.countDown(); }
    }

    @Test void skippedConditionalRevisionAlsoSatisfiesDownstreamLocalRetry() throws Exception {
        var analyses = new AtomicInteger(); var research = new AtomicInteger(); var revisions = new AtomicInteger();
        try (var engine = engine(context -> {
            return switch (context.node().role()) {
                case "researcher" -> {
                    research.incrementAndGet();
                    yield new WorkDagExecutor.Result("evidence", List.of(new CitationVerifier.EvidenceChunk("1", "local", "Alpha Accuracy 96.88%.")));
                }
                case "synthesizer" -> new WorkDagExecutor.Result("Alpha Accuracy 96.88%[资料1].");
                case "analyst" -> {
                    if (analyses.incrementAndGet() == 1) throw new IllegalStateException("fixture");
                    yield new WorkDagExecutor.Result("analysis complete");
                }
                case "reviser" -> { revisions.incrementAndGet(); yield new WorkDagExecutor.Result("should be skipped"); }
                default -> throw new AssertionError("Verifier cannot call the executor");
            };
        }); var ignored = login(owner)) {
            var plan = new WorkDagPlan(List.of(new WorkDagNode("r", "researcher", List.of()),
                    new WorkDagNode("s", "synthesizer", List.of("r")), new WorkDagNode("v", "verifier", List.of("s")),
                    new WorkDagNode("fix", "reviser", List.of("v")), new WorkDagNode("a", "analyst", List.of("fix"))));
            var run = submit(engine, owner, plan);
            await(engine, owner, run.runId(), value -> value.status().equals("PARTIAL_FAILED") && value.activeNodeCount() == 0);
            engine.retry(owner, run.runId(), "a");
            var done = await(engine, owner, run.runId(), value -> value.status().equals("SUCCEEDED"));
            assertThat(done.nodes().stream().filter(node -> node.id().equals("fix")).findFirst().orElseThrow().status()).isEqualTo("SKIPPED");
            assertThat(analyses).hasValue(2); assertThat(research).hasValue(1); assertThat(revisions).hasValue(0);
        }
    }

    @Test void durableTraceProjectionKeepsSuccessfulIntervalsOlderThanPendingSpanTtl() {
        var traces = new TaskTraceStore(new ObjectMapper(), directory.resolve("traces"), java.time.Clock.systemUTC());
        long old = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(2);
        String run = UUID.randomUUID().toString();
        var projected = traces.replaceTaskTrace(owner, run, "SUCCEEDED", "work", List.of(
                new TaskTraceStore.TimedTaskSpan("llm", "dag_planner", "SUCCEEDED", old, 30, java.util.Map.of()),
                new TaskTraceStore.TimedTaskSpan("rag", "dag_researcher", "SUCCEEDED", old + 10, 40, java.util.Map.of())));
        assertThat(projected.spans()).hasSize(2);
        assertThat(projected.startedAt()).isEqualTo(old);
        assertThat(projected.spans().get(1).offsetMs()).isEqualTo(10);
        assertThat(traces.getTrace(owner, run).spans()).hasSize(2);
    }
}
