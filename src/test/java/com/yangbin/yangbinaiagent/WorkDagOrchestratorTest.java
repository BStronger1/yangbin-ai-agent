package com.yangbin.yangbinaiagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.governance.TaskTraceStore;
import com.yangbin.yangbinaiagent.rag.CitationVerifier;
import com.yangbin.yangbinaiagent.security.UserContext;
import com.yangbin.yangbinaiagent.work.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.*;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.*;

/** Offline state-machine and concurrency contracts: no provider, network, or Spring context. */
class WorkDagOrchestratorTest {
    @TempDir Path root;
    final ObjectMapper json = new ObjectMapper();
    final String owner = "a".repeat(32), other = "b".repeat(32);
    final UserContext.User user = new UserContext.User(owner, "user");
    final CitationVerifier verifier = new CitationVerifier();
    final List<WorkDagOrchestrator> opened = new ArrayList<>();
    TaskTraceStore traces;

    @org.junit.jupiter.api.AfterEach void close() { opened.forEach(WorkDagOrchestrator::close); }
    WorkDagOrchestrator engine(WorkDagExecutor executor) throws java.io.IOException {
        if (traces == null) traces = new TaskTraceStore(json, root.resolve("trace"), Clock.systemUTC());
        var engine = new WorkDagOrchestrator(json, root.resolve("work"), executor, verifier, traces);
        opened.add(engine); return engine;
    }
    WorkDagNode node(String id, String role, String... dependencies) {
        return new WorkDagNode(id, role, List.of(dependencies));
    }
    WorkDagPlan graph(WorkDagNode... nodes) { return new WorkDagPlan(List.of(nodes)); }
    WorkDagPlan branches() {
        return graph(node("p", "planner"), node("r", "researcher", "p"),
                node("a", "analyst", "p"), node("s", "synthesizer", "r", "a"));
    }
    WorkDagRun submit(WorkDagOrchestrator engine, WorkDagPlan plan) throws Exception {
        return engine.submit(owner, UUID.randomUUID().toString(), "离线证据整理", plan);
    }
    WorkDagRun await(WorkDagOrchestrator engine, String id, Predicate<WorkDagRun> predicate) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
        while (System.nanoTime() < deadline) {
            var run = engine.get(owner, id);
            if (predicate.test(run)) return run;
            Thread.sleep(10);
        }
        throw new AssertionError("DAG did not reach expected state: " + engine.get(owner, id));
    }
    WorkDagRun complete(WorkDagOrchestrator engine, String id) throws Exception {
        return await(engine, id, r -> Set.of("SUCCEEDED", "PARTIAL_FAILED", "CANCELLED").contains(r.status())
                && r.activeNodeCount() == 0 && r.nodes().stream().noneMatch(n -> n.status().equals("RUNNING")));
    }

    @Test void rejectsCyclesDanglingDependenciesAndMoreThanSixNodesBeforeExecution() throws Exception {
        var calls = new AtomicInteger();
        var engine = engine(ctx -> { calls.incrementAndGet(); return new WorkDagExecutor.Result("unused"); });
        try (var ignored = UserContext.open(user)) {
            assertThatThrownBy(() -> submit(engine, graph(node("p", "planner", "a"), node("a", "analyst", "p"))))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> submit(engine, graph(node("p", "planner", "missing"))))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> submit(engine, graph(node("p", "planner"), node("r", "researcher"),
                    node("a", "analyst"), node("s", "synthesizer"), node("v", "verifier"),
                    node("x", "reviser"), node("z", "planner")))).isInstanceOf(IllegalArgumentException.class);
            assertThat(engine.list(owner)).isEmpty();
            assertThat(calls).hasValue(0);
        }
    }

    @Test void rejectsDuplicateIdsUnknownRolesAndPathTraversal() throws Exception {
        var engine = engine(ctx -> new WorkDagExecutor.Result("unused"));
        try (var ignored = UserContext.open(user)) {
            assertThatThrownBy(() -> submit(engine, graph(node("same", "planner"), node("same", "analyst"))))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> submit(engine, graph(node("p", "shell")))).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> submit(engine, graph(node("../escape", "planner")))).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> engine.get(owner, "../../outside")).isInstanceOf(NoSuchElementException.class);
            assertThatThrownBy(() -> engine.submit(owner, "../escape", "x", branches())).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test void countDownLatchProvesRealParallelBranchesAndTraceIntervalsOverlap() throws Exception {
        var entered = new CountDownLatch(2); var release = new CountDownLatch(1);
        var active = new AtomicInteger(); var peak = new AtomicInteger();
        var engine = engine(ctx -> {
            assertThat(UserContext.current().id()).isEqualTo(owner);
            int count = active.incrementAndGet(); peak.accumulateAndGet(count, Math::max);
            try {
                if (Set.of("r", "a").contains(ctx.node().id())) {
                    entered.countDown();
                    if (!entered.await(5, TimeUnit.SECONDS)) throw new AssertionError("Both independent nodes must enter together");
                    if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("Parent must observe simultaneous execution");
                }
                return new WorkDagExecutor.Result("private-output-should-not-be-traced");
            } finally { active.decrementAndGet(); }
        });
        try (var ignored = UserContext.open(user)) {
            var run = submit(engine, branches());
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            var during = engine.get(owner, run.runId());
            assertThat(during.nodes().stream().filter(n -> n.status().equals("RUNNING")).count()).isEqualTo(2);
            Thread.sleep(40); release.countDown();
            var finished = complete(engine, run.runId());
            assertThat(finished.status()).isEqualTo("SUCCEEDED"); assertThat(peak).hasValue(2);
            var r = finished.nodes().stream().filter(n -> n.id().equals("r")).findFirst().orElseThrow();
            var a = finished.nodes().stream().filter(n -> n.id().equals("a")).findFirst().orElseThrow();
            assertThat(Math.max(r.startedAt(), a.startedAt())).isLessThan(Math.min(r.startedAt()+r.durationMs(), a.startedAt()+a.durationMs()));
            var trace = traces.getTrace(owner, run.runId());
            assertThat(trace.spans()).hasSize(4);
            var parallel = trace.spans().stream().filter(s -> s.name().contains("researcher") || s.name().contains("analyst")).toList();
            assertThat(parallel).hasSize(2);
            assertThat(Math.max(parallel.get(0).offsetMs(), parallel.get(1).offsetMs()))
                    .isLessThan(Math.min(parallel.get(0).offsetMs()+parallel.get(0).durationMs(),parallel.get(1).offsetMs()+parallel.get(1).durationMs()));
            assertThat(Files.readString(root.resolve("trace").resolve(owner).resolve("traces.jsonl")))
                    .doesNotContain("private-output-should-not-be-traced", "离线证据整理");
        } finally { release.countDown(); }
    }

    @Test void failedNodeRetryReusesSuccessfulUpstreamAndSiblingExactlyOnce() throws Exception {
        var counts = new ConcurrentHashMap<String, AtomicInteger>();
        var engine = engine(ctx -> {
            int call = counts.computeIfAbsent(ctx.node().id(), k -> new AtomicInteger()).incrementAndGet();
            if (ctx.node().id().equals("a") && call == 1) throw new IllegalStateException("private-provider-error");
            if (ctx.node().id().equals("s")) assertThat(ctx.upstream()).containsKeys("r", "a");
            return new WorkDagExecutor.Result(ctx.node().id()+"-output");
        });
        try (var ignored = UserContext.open(user)) {
            var run = submit(engine, branches());
            assertThat(complete(engine, run.runId()).status()).isEqualTo("PARTIAL_FAILED");
            assertThat(engine.get(owner, run.runId()).nodes().stream().filter(n -> n.id().equals("s")).findFirst().orElseThrow().attempts()).isZero();
            assertThatThrownBy(() -> engine.retry(owner, run.runId(), "p")).isInstanceOf(IllegalStateException.class);
            engine.retry(owner, run.runId(), "a");
            var finished = complete(engine, run.runId());
            assertThat(finished.status()).isEqualTo("SUCCEEDED");
            assertThat(counts.get("p")).hasValue(1); assertThat(counts.get("r")).hasValue(1);
            assertThat(counts.get("a")).hasValue(2); assertThat(counts.get("s")).hasValue(1);
            assertThat(json.writeValueAsString(finished)).doesNotContain("private-provider-error");
        }
    }

    @Test void tableMisattributionTriggersExactlyOneRevisionAndSecondDeterministicVerification() throws Exception {
        var counts = new ConcurrentHashMap<String, AtomicInteger>();
        var table = new CitationVerifier.EvidenceChunk("1", "local-table", "| Model | Accuracy (%) |\n|---|---|\n| Alpha | 96.88 |\n| Beta | 93.75 |", "table", 1);
        var engine = engine(ctx -> {
            counts.computeIfAbsent(ctx.node().role(), k -> new AtomicInteger()).incrementAndGet();
            return switch (ctx.node().role()) {
                case "researcher" -> new WorkDagExecutor.Result("evidence", List.of(table));
                case "synthesizer" -> new WorkDagExecutor.Result("Alpha Accuracy 93.75%[资料1].");
                case "reviser" -> {
                    assertThat(ctx.verification().evidenceSpans()).anyMatch(span -> !span.misboundTableClaims().isEmpty());
                    yield new WorkDagExecutor.Result("Alpha Accuracy 96.88%[资料1].");
                }
                case "verifier" -> throw new AssertionError("Verifier must never call model/executor");
                default -> new WorkDagExecutor.Result("local preparation");
            };
        });
        try (var ignored = UserContext.open(user)) {
            var run = submit(engine, WorkDagPlan.standard());
            var done = complete(engine, run.runId());
            assertThat(done.status()).isEqualTo("SUCCEEDED");
            assertThat(done.revisionTriggered()).isTrue();
            assertThat(done.initialVerification().faithfulnessScore()).isLessThan(1.0);
            assertThat(done.verification().faithfulnessScore()).isEqualTo(1.0);
            assertThat(done.verification().ungroundedSentences()).isEmpty();
            assertThat(counts.get("reviser")).hasValue(1); assertThat(counts).doesNotContainKey("verifier");
            assertThat(done.result()).contains("96.88");
        }
    }

    @Test void supportedDraftSkipsReviserWithoutCallingExecutor() throws Exception {
        var revisions = new AtomicInteger();
        var evidence = new CitationVerifier.EvidenceChunk("1", "local", "Alpha Accuracy 96.88%.");
        var engine = engine(ctx -> {
            if (ctx.node().role().equals("reviser")) revisions.incrementAndGet();
            if (ctx.node().role().equals("researcher")) return new WorkDagExecutor.Result("evidence", List.of(evidence));
            return new WorkDagExecutor.Result("Alpha Accuracy 96.88%[资料1].");
        });
        try (var ignored = UserContext.open(user)) {
            var done = complete(engine, submit(engine, WorkDagPlan.standard()).runId());
            assertThat(done.status()).isEqualTo("SUCCEEDED"); assertThat(done.revisionTriggered()).isFalse();
            assertThat(revisions).hasValue(0);
            assertThat(done.nodes().stream().filter(n -> n.role().equals("reviser")).findFirst().orElseThrow().status()).isEqualTo("SKIPPED");
        }
    }

    @Test void revisionStillUnsupportedNeverLoopsOrClaimsCleanVerification() throws Exception {
        var calls = new AtomicInteger();
        var engine = engine(ctx -> {
            if (ctx.node().role().equals("reviser")) calls.incrementAndGet();
            if (ctx.node().role().equals("researcher")) return new WorkDagExecutor.Result("evidence", List.of(new CitationVerifier.EvidenceChunk("1", "local", "Alpha Accuracy 96.88%.")));
            return new WorkDagExecutor.Result("Alpha Accuracy 12.34%[资料1].");
        });
        try (var ignored = UserContext.open(user)) {
            var done = complete(engine, submit(engine, WorkDagPlan.standard()).runId());
            assertThat(calls).hasValue(1); assertThat(done.verification().faithfulnessScore()).isLessThan(1.0);
            assertThat(done.verification().ungroundedSentences()).isNotEmpty();
            var reviser = done.nodes().stream().filter(n -> n.role().equals("reviser")).findFirst().orElseThrow();
            assertThatThrownBy(() -> engine.retry(owner, done.runId(), reviser.id())).isInstanceOf(IllegalStateException.class);
            assertThat(calls).hasValue(1);
        }
    }

    @Test void revisionCannotRewriteSupportedSentenceAndSpentRepairBudgetSurvivesRestart() throws Exception {
        var revisions = new AtomicInteger();
        String draft = "Alpha Accuracy 96.88%[资料1]. Beta Accuracy 12.34%[资料1].";
        var engine = engine(ctx -> {
            if (ctx.node().role().equals("researcher")) return new WorkDagExecutor.Result("evidence", List.of(
                    new CitationVerifier.EvidenceChunk("1", "local", "Alpha Accuracy 96.88%. Beta Accuracy 93.75%.")));
            if (ctx.node().role().equals("reviser")) { revisions.incrementAndGet(); return new WorkDagExecutor.Result("Beta Accuracy 93.75%[资料1]."); }
            return new WorkDagExecutor.Result(draft);
        });
        try (var ignored = UserContext.open(user)) {
            var failed = complete(engine, submit(engine, WorkDagPlan.standard()).runId());
            assertThat(failed.status()).isEqualTo("PARTIAL_FAILED");
            assertThat(failed.result()).isEqualTo(draft);
            assertThat(failed.verification()).isEqualTo(failed.initialVerification());
            assertThat(failed.nodes().stream().filter(n -> n.role().equals("reviser")).findFirst().orElseThrow().status()).isEqualTo("FAILED");
            assertThatThrownBy(() -> engine.retry(owner, failed.runId(), "reviser")).isInstanceOf(IllegalStateException.class);
            engine.close();
            var recovered = engine(ctx -> { revisions.incrementAndGet(); return new WorkDagExecutor.Result("must not run"); });
            assertThatThrownBy(() -> recovered.retry(owner, failed.runId(), "reviser")).isInstanceOf(IllegalStateException.class);
            assertThat(revisions).hasValue(1);
        }
    }

    @Test void cancelInterruptsRunningNodeAndCancelsAllUnstartedNodes() throws Exception {
        var started = new CountDownLatch(1); var interrupted = new CountDownLatch(1); var calls = new AtomicInteger();
        var engine = engine(ctx -> {
            calls.incrementAndGet(); started.countDown();
            try { new CountDownLatch(1).await(); }
            catch (InterruptedException ex) { interrupted.countDown(); throw ex; }
            return new WorkDagExecutor.Result("never");
        });
        try (var ignored = UserContext.open(user)) {
            var run = submit(engine, branches()); assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            engine.cancel(owner, run.runId());
            assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
            var cancelled = complete(engine, run.runId());
            assertThat(cancelled.status()).isEqualTo("CANCELLED");
            assertThat(cancelled.nodes()).allMatch(n -> n.status().equals("CANCELLED"));
            assertThat(calls).hasValue(1);
            assertThatThrownBy(() -> engine.retry(owner, run.runId(), "p")).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test void ownershipIsCheckedForEveryOperationAndDiskRecovery() throws Exception {
        var engine = engine(ctx -> new WorkDagExecutor.Result("private-owner-answer")); String id;
        try (var ignored = UserContext.open(user)) { id = complete(engine, submit(engine, branches()).runId()).runId(); }
        try (var ignored = UserContext.open(new UserContext.User(other, "user"))) {
            assertThat(engine.list(other)).isEmpty();
            assertThatThrownBy(() -> engine.get(other, id)).isInstanceOf(RuntimeException.class);
            assertThatThrownBy(() -> engine.get(owner, id)).isInstanceOf(RuntimeException.class);
            assertThatThrownBy(() -> engine.list(owner)).isInstanceOf(RuntimeException.class);
            assertThatThrownBy(() -> engine.cancel(owner, id)).isInstanceOf(RuntimeException.class);
            assertThatThrownBy(() -> engine.retry(owner, id, "p")).isInstanceOf(RuntimeException.class);
            assertThatThrownBy(() -> engine.submit(owner, UUID.randomUUID().toString(), "attack", branches())).isInstanceOf(RuntimeException.class);
        }
        assertThatThrownBy(() -> engine.get(owner, id)).isInstanceOf(RuntimeException.class);
    }

    @Test void requestIdIsIdempotentAndSurvivesRestartWithoutRepeatingCompletedModels() throws Exception {
        var calls = new AtomicInteger(); var engine = engine(ctx -> { calls.incrementAndGet(); return new WorkDagExecutor.Result("saved"); });
        String request = UUID.randomUUID().toString();
        try (var ignored = UserContext.open(user)) {
            var run = engine.submit(owner, request, "same", branches());
            assertThat(engine.submit(owner, request, "same", branches()).runId()).isEqualTo(run.runId());
            var done = complete(engine, run.runId()); engine.close();
            assertThat(calls).hasValue(4);
            var recovered = engine(ctx -> { throw new AssertionError("Successful outputs must not be replayed"); });
            assertThat(recovered.get(owner, run.runId()).nodes()).isEqualTo(done.nodes());
            assertThat(recovered.submit(owner, request, "same", branches()).runId()).isEqualTo(run.runId());
            assertThat(recovered.list(owner)).hasSize(1);
            assertThatThrownBy(() -> recovered.submit(owner, request, "changed", branches())).isInstanceOf(IllegalStateException.class);
            assertThat(Files.isRegularFile(root.resolve("work").resolve(owner).resolve("dag").resolve(run.runId()+".json"))).isTrue();
        }
    }

    @Test void failedCheckpointRestoresAndRetryReusesPersistedOutputs() throws Exception {
        var calls = new AtomicInteger(); var first = engine(ctx -> {
            if (ctx.node().id().equals("a")) throw new IllegalStateException("offline failure");
            calls.incrementAndGet(); return new WorkDagExecutor.Result(ctx.node().id()+"-saved");
        });
        try (var ignored = UserContext.open(user)) {
            var failed = complete(first, submit(first, branches()).runId()); first.close();
            assertThat(failed.status()).isEqualTo("PARTIAL_FAILED");
            var retryCalls = new ConcurrentHashMap<String, AtomicInteger>();
            var recovered = engine(ctx -> {
                retryCalls.computeIfAbsent(ctx.node().id(), k -> new AtomicInteger()).incrementAndGet();
                assertThat(ctx.node().id()).isNotIn("p", "r");
                if (ctx.node().id().equals("s")) assertThat(ctx.upstream().get("r").output()).isEqualTo("r-saved");
                return new WorkDagExecutor.Result("recovered");
            });
            recovered.retry(owner, failed.runId(), "a");
            assertThat(complete(recovered, failed.runId()).status()).isEqualTo("SUCCEEDED");
            assertThat(retryCalls.keySet()).containsExactlyInAnyOrder("a", "s");
            assertThat(calls).hasValue(2);
        }
    }

    @Test void refusesSymbolicLinkSnapshotDirectoryWithoutWritingOutsideOwner() throws Exception {
        Path outside = Files.createDirectory(root.resolve("outside"));
        Path work = Files.createDirectory(root.resolve("work"));
        var engine = engine(ctx -> new WorkDagExecutor.Result("must never run"));
        Files.createSymbolicLink(work.resolve(owner), outside);
        try (var ignored = UserContext.open(user)) {
            assertThatThrownBy(() -> submit(engine, branches())).isInstanceOf(Exception.class);
            try (var files = Files.list(outside)) { assertThat(files.count()).isZero(); }
        }
    }

    @Test void moreReadyNodesNeverExceedTwoWorkers() throws Exception {
        var entered = new CountDownLatch(2); var release = new CountDownLatch(1);
        var active = new AtomicInteger(); var peak = new AtomicInteger(); var calls = new AtomicInteger();
        var engine = engine(ctx -> {
            calls.incrementAndGet(); peak.accumulateAndGet(active.incrementAndGet(), Math::max); entered.countDown();
            try { if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("release timeout"); }
            finally { active.decrementAndGet(); }
            return new WorkDagExecutor.Result("bounded");
        });
        try (var ignored = UserContext.open(user)) {
            var run = submit(engine, graph(node("p", "planner"), node("r", "researcher"), node("a", "analyst")));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue(); assertThat(calls).hasValue(2);
            release.countDown(); assertThat(complete(engine, run.runId()).status()).isEqualTo("SUCCEEDED");
            assertThat(calls).hasValue(3); assertThat(peak).hasValue(2);
        } finally { release.countDown(); }
    }

    @Test void processLossRestoresRunningNodeAsFailedWithoutReplayingSuccessfulParent() throws Exception {
        var original = engine(ctx -> new WorkDagExecutor.Result(ctx.node().id()+"-saved"));
        try (var ignored = UserContext.open(user)) {
            var done = complete(original, submit(original, branches()).runId()); original.close();
            Path checkpoint = root.resolve("work").resolve(owner).resolve("dag").resolve(done.runId()+".json");
            var disk = json.readTree(checkpoint.toFile());
            ((com.fasterxml.jackson.databind.node.ObjectNode) disk).put("status", "RUNNING");
            for (var snapshot : disk.withArray("nodes")) {
                var mutable = (com.fasterxml.jackson.databind.node.ObjectNode) snapshot;
                if (snapshot.get("id").asText().equals("a")) mutable.put("status", "RUNNING").putNull("output");
                if (snapshot.get("id").asText().equals("s")) mutable.put("status", "PENDING").put("attempts",0).put("startedAt",0).put("durationMs",0).putNull("output");
            }
            json.writeValue(checkpoint.toFile(), disk);
            var calls = new ConcurrentHashMap<String, AtomicInteger>();
            var recovered = engine(ctx -> { calls.computeIfAbsent(ctx.node().id(), k -> new AtomicInteger()).incrementAndGet(); return new WorkDagExecutor.Result("recovered"); });
            var interrupted = recovered.get(owner, done.runId());
            assertThat(interrupted.status()).isEqualTo("PARTIAL_FAILED");
            assertThat(interrupted.nodes().stream().filter(n -> n.id().equals("a")).findFirst().orElseThrow().status()).isEqualTo("FAILED");
            assertThat(calls).isEmpty();
            recovered.retry(owner, done.runId(), "a");
            assertThat(complete(recovered, done.runId()).status()).isEqualTo("SUCCEEDED");
            assertThat(calls.keySet()).containsExactlyInAnyOrder("a", "s");
        }
    }
}
