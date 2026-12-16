package com.yangbin.yangbinaiagent.work;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.governance.TaskTraceStore;
import com.yangbin.yangbinaiagent.rag.CitationVerifier;
import com.yangbin.yangbinaiagent.security.UserContext;
import com.yangbin.yangbinaiagent.runtime.AgentEventBus;
import com.yangbin.yangbinaiagent.runtime.AgentRuntimeEvent;
import jakarta.annotation.PreDestroy;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.*;

/**
 * Six-role checkpointed DAG with two globally bounded workers. There is no polling coordinator,
 * recursive executor, automatic model retry, network client, or model-based quality judgement here.
 * Every transition is serialized; role execution is outside the lock and genuinely concurrent.
 */
@Service
public class WorkDagOrchestrator implements AutoCloseable {
    private static final String UUID_PATTERN = "[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}";
    private static final Set<String> NODE_STATUSES = Set.of("PENDING", "RUNNING", "SUCCEEDED", "FAILED", "SKIPPED", "CANCELLED");
    private static final Set<String> DEPENDENCY_COMPLETE = Set.of("SUCCEEDED", "SKIPPED");
    private static final int MAX_ACTIVE = 16, MAX_OWNER_RUNS = 100;
    private static final long MAX_FILE_BYTES = 4 * 1024 * 1024;
    private static final int MAX_SUBSCRIPTIONS = 32, EVENT_QUEUE_CAPACITY = 32;
    private static final Set<String> TERMINAL_STATUSES = Set.of("SUCCEEDED", "PARTIAL_FAILED", "FAILED", "CANCELLED");
    private static final String REVIEW = "AWAITING_HUMAN_REVIEW";
    private final AgentEventBus eventBus;
    private final ObjectMapper json;
    private final Path root;
    private final WorkDagExecutor executor;
    private final CitationVerifier verifier;
    private final TaskTraceStore traces;
    private final ThreadPoolExecutor workers;
    private final Scheduler eventDelivery = Schedulers.newBoundedElastic(2, 64, "work-dag-events", 60, true);
    private final Map<String, RunState> runs = new LinkedHashMap<>();
    private int subscriptionCount;
    private boolean closed;

    @Autowired
    public WorkDagOrchestrator(ObjectMapper json, WorkDagExecutor executor, CitationVerifier verifier,
                               TaskTraceStore traces, @Value("${app.work.dir:tmp/work}") String directory, AgentEventBus eventBus) throws IOException {
        this(json, Path.of(directory), executor, verifier, traces, eventBus);
    }
    public WorkDagOrchestrator(ObjectMapper json, Path root, WorkDagExecutor executor,
                               CitationVerifier verifier, TaskTraceStore traces) throws IOException {
        this(json, root, executor, verifier, traces, null);
    }
    public WorkDagOrchestrator(ObjectMapper json, Path root, WorkDagExecutor executor,
                               CitationVerifier verifier, TaskTraceStore traces, AgentEventBus eventBus) throws IOException {
        this.eventBus = eventBus;
        this.json = Objects.requireNonNull(json); this.root = root.toAbsolutePath().normalize();
        this.executor = Objects.requireNonNull(executor); this.verifier = Objects.requireNonNull(verifier); this.traces = traces;
        checkPath(this.root); Files.createDirectories(this.root); checkPath(this.root);
        this.workers = new ThreadPoolExecutor(2, 2, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(32), action -> {
            Thread thread = new Thread(action, "work-dag-worker"); thread.setDaemon(true); return thread;
        }, new ThreadPoolExecutor.AbortPolicy());
        restore();
    }

    public synchronized WorkDagRun submit(String owner, String requestId, String prompt, WorkDagPlan plan) throws IOException {
        authorize(owner); ensureOpen();
        if (requestId == null || !requestId.matches("[a-zA-Z0-9_-]{1,100}")) throw new IllegalArgumentException("无效的幂等请求编号");
        if (prompt == null || prompt.isBlank() || prompt.length() > 12000) throw new IllegalArgumentException("请输入 1–12000 字的任务与材料");
        WorkDagPlan checked = plan == null ? WorkDagPlan.standard() : plan; checked.validate();
        String text = prompt.strip();
        for (RunState previous : runs.values()) if (previous.owner.equals(owner) && previous.requestId.equals(requestId)) {
            checkPath(path(owner, previous.id));
            if (!previous.prompt.equals(text) || !previous.plan.equals(checked)) throw new IllegalStateException("请求编号已用于其他内容");
            return snapshot(previous);
        }
        requireCapacity(owner);
        if (runs.values().stream().filter(r -> r.owner.equals(owner)).count() >= MAX_OWNER_RUNS)
            throw new IllegalStateException("当前账号 DAG 任务已达 100 条上限");
        RunState run = new RunState(UUID.randomUUID().toString(), requestId, owner, text, checked, System.currentTimeMillis());
        persist(run); // durable reservation before any role may execute
        runs.put(key(owner, run.id), run); dispatch(run); return snapshot(run);
    }
    public synchronized List<WorkDagRun> list(String owner) throws IOException {
        authorize(owner); checkPath(folder(owner));
        List<WorkDagRun> result = new ArrayList<>();
        for (RunState run : runs.values()) if (run.owner.equals(owner)) { checkPath(path(owner, run.id)); result.add(snapshot(run)); }
        result.sort(Comparator.comparingLong(WorkDagRun::startedAt).reversed().thenComparing(WorkDagRun::runId));
        return List.copyOf(result);
    }
    public synchronized WorkDagRun get(String owner, String runId) throws IOException { return snapshot(owned(owner, runId)); }

    /** A complete immutable snapshot is the resumption cursor; no historical payload replay is retained. */
    public record DagState(long seq, WorkDagRun run, boolean terminal) {}
    public record DagEvent(String event, Object data) {}

    public synchronized Flux<DagEvent> events(String owner, String runId) throws IOException {
        RunState run = owned(owner, runId); // Capture the authenticated identity before reactive dispatch.
        ensureOpen();
        return Flux.defer(() -> {
            synchronized (WorkDagOrchestrator.this) {
                ensureOpen();
                DagEvent first = stateEvent(run);
                if (terminal(run)) return Flux.just(first, new DagEvent("done", "[DONE]"));
                if (subscriptionCount >= MAX_SUBSCRIPTIONS)
                    return Flux.error(new IllegalStateException("DAG 事件订阅已满，请稍后刷新"));
                var subscriber = Sinks.many().unicast().<DagEvent>onBackpressureBuffer(new ArrayBlockingQueue<>(EVENT_QUEUE_CAPACITY));
                run.subscribers.add(subscriber); subscriptionCount++;
                // Registration and the first snapshot share the transition lock: no subscribe/read gap.
                subscriber.tryEmitNext(first);
                return subscriber.asFlux().publishOn(eventDelivery, false, 1)
                        .doFinally(signal -> removeSubscription(run, subscriber));
            }
        });
    }
    public synchronized int activeSubscriptionCount() { return subscriptionCount; }

    private synchronized void removeSubscription(RunState run, Sinks.Many<DagEvent> subscriber) {
        if (run.subscribers.remove(subscriber)) subscriptionCount--;
    }
    private static boolean terminal(RunState run) {
        // A review ends this SSE segment; approval starts a new segment with a higher sequence.
        return run.inFlight == 0 && (REVIEW.equals(run.status) || (run.finishedAt > 0 && TERMINAL_STATUSES.contains(run.status)));
    }
    private DagEvent stateEvent(RunState run) {
        return new DagEvent("dag_state", new DagState(run.seq, snapshot(run), terminal(run)));
    }
    /** Called only under the transition lock. Subscriber I/O always runs on eventDelivery. */
    private void publish(RunState run) {
        if (run.subscribers.isEmpty()) return;
        DagEvent event = stateEvent(run);
        for (var subscriber : List.copyOf(run.subscribers)) {
            if (subscriber.tryEmitNext(event).isFailure()) {
                removeSubscription(run, subscriber);
                subscriber.tryEmitError(new IllegalStateException("DAG 事件接收过慢，请重新查询最新快照"));
            } else if (terminal(run)) {
                removeSubscription(run, subscriber);
                if (subscriber.tryEmitNext(new DagEvent("done", "[DONE]")).isFailure())
                    subscriber.tryEmitError(new IllegalStateException("DAG 事件接收过慢，请重新查询最新快照"));
                else subscriber.tryEmitComplete();
            }
        }
    }

    /** Re-admit exactly the failed node and its not-yet-executed descendants. Successful nodes are immutable.
     * A deliberately SKIPPED conditional revision is a completed dependency and consumes no model call. */
    public synchronized WorkDagRun retry(String owner, String runId, String nodeId) throws IOException {
        RunState run = owned(owner, runId); ensureOpen();
        NodeState node = run.nodes.get(nodeId);
        if (node == null) throw new NoSuchElementException("节点不存在或不可访问");
        if (!node.status.equals("FAILED") || !run.status.equals("PARTIAL_FAILED") || run.inFlight > 0)
            throw new IllegalStateException("仅可在运行结束后重试失败节点");
        if (node.node.dependsOn().stream().anyMatch(id -> !DEPENDENCY_COMPLETE.contains(run.nodes.get(id).status)))
            throw new IllegalStateException("上游节点尚未全部成功");
        if (node.node.role().equals("reviser") && run.revisionTriggered)
            throw new IllegalStateException("此任务已用完一次有界修订，不会再次调用修订模型");
        requireCapacity(owner);
        run.eligible.clear(); run.eligible.add(nodeId);
        for (WorkDagNode next : run.plan.validate()) if (next.dependsOn().stream().anyMatch(run.eligible::contains)) run.eligible.add(next.id());
        node.status = "PENDING"; node.error = null; node.startedAt = 0; node.durationMs = 0;
        run.status = "RUNNING"; run.finishedAt = 0;
        persist(run); dispatch(run); return snapshot(run);
    }
    public synchronized WorkDagRun resumeAfterHumanReview(String owner, String runId, String nodeId,
            String editedOutput, String decisionNote, boolean approve) throws IOException {
        RunState run = owned(owner, runId); ensureOpen();
        if (!REVIEW.equals(run.status) || !Objects.equals(run.pausedNodeId, nodeId) || run.inFlight != 0)
            throw new IllegalStateException("请刷新并确认当前人工检查点");
        NodeState node = run.nodes.get(nodeId);
        String note = Objects.toString(decisionNote, "");
        if (note.length() > 2000) throw new IllegalArgumentException("审阅意见最多 2000 字");
        String output = approve && editedOutput != null ? editedOutput : node.output;
        validateResult(new WorkDagExecutor.Result(output, node.evidence));
        boolean edited = !output.equals(node.output);
        if (approve) requireCapacity(owner);

        // Stage the decision on a copy. Failed atomic writes leave the original review retryable.
        RunState next = restored(snapshot(run));
        next.pausedNodeId = null;
        next.reviews.add(new WorkDagRun.Review(nodeId, approve, edited, note, System.currentTimeMillis()));
        if (approve) {
            next.status = "RUNNING"; next.finishedAt = 0;
            next.nodes.get(nodeId).output = output;
            if (edited && node.node.role().equals("reviser"))
                next.verification = verifier.verify(output, context(next, next.nodes.get(nodeId)).evidence());
            if (Set.of("synthesizer", "reviser").contains(node.node.role())
                    || next.plan.nodes().stream().noneMatch(n -> n.role().equals("synthesizer"))) next.result = output;
        } else {
            next.status = "CANCELLED"; next.finishedAt = System.currentTimeMillis();
            for (NodeState pending : next.nodes.values()) if (pending.status.equals("PENDING")) pending.status = "CANCELLED";
        }
        persist(next);
        runs.put(key(owner, runId), next);
        projectTrace(next);
        if (approve) {
            dispatch(next);
            if (eventBus != null) eventBus.publish(new AgentRuntimeEvent(null, runId, null, owner,
                    AgentRuntimeEvent.Workspace.WORK, AgentRuntimeEvent.Stage.EXECUTION,
                    AgentRuntimeEvent.EventType.WORK_DAG_HITL_RESUMED, AgentRuntimeEvent.Status.SUCCEEDED,
                    System.currentTimeMillis(), Map.of("audited", true, "applied", edited, "count", next.reviews.size())));
        }
        return snapshot(next);
    }

    public synchronized WorkDagRun cancel(String owner, String runId) throws IOException {
        RunState run = owned(owner, runId);
        if (REVIEW.equals(run.status)) return resumeAfterHumanReview(owner, runId, run.pausedNodeId, null, null, false);
        if (run.status.equals("CANCELLED") || run.status.equals("SUCCEEDED")) return snapshot(run);
        run.status = "CANCELLED"; run.finishedAt = System.currentTimeMillis();
        for (NodeState node : run.nodes.values()) if (node.status.equals("PENDING") || node.status.equals("RUNNING")) {
            if (node.startedAt > 0) node.durationMs = elapsed(node.startedAt);
            node.status = "CANCELLED"; node.error = null;
            cancelFuture(run, node);
        }
        try { persist(run); }
        catch (IOException failure) {
            // Cancellation has already stopped the graph in memory. Readers must still observe it,
            // including terminal cleanup when only queued workers were cancelled.
            publish(run);
            throw failure;
        } finally { projectTrace(run); }
        return snapshot(run);
    }

    private void dispatch(RunState run) {
        if (!Set.of("RUNNING", "PARTIAL_FAILED").contains(run.status) || closed) return;
        for (NodeState node : run.nodes.values()) {
            if (run.inFlight >= 2) break;
            if (!node.status.equals("PENDING") || node.future != null || !run.eligible.contains(node.node.id())) continue;
            if (node.node.dependsOn().stream().anyMatch(id -> !DEPENDENCY_COMPLETE.contains(run.nodes.get(id).status))) continue;
            if (node.node.role().equals("reviser") && !needsRevision(run.verification)) {
                node.status = "SKIPPED";
                try { persist(run); } catch (IOException error) { storageFailed(run, node); }
                continue;
            }
            // Run a ready gate exclusively, so even parallel gates cannot overwrite one another.
            boolean gate = run.plan.pauseAfterNodeIds().contains(node.node.id());
            if (gate && run.inFlight != 0) break;
            FutureTask<Void> future = new FutureTask<>(() -> { execute(run, node); return null; });
            node.future = future; node.inFlight = true; run.inFlight++;
            try { workers.execute(future); if (gate) break; }
            catch (RejectedExecutionException rejected) {
                run.inFlight--; node.inFlight = false; node.future = null; node.status = "FAILED"; node.error = "有界执行队列已满，请稍后仅重试该节点";
                run.status = "PARTIAL_FAILED";
                run.seq++; publish(run);
            }
        }
        settle(run);
    }
    private void execute(RunState run, NodeState node) {
        synchronized (this) { node.executing = true; }
        WorkDagExecutor.Result result = null; CitationVerifier.Report report = null; Exception failure = null;
        String previousRequest = MDC.get("requestId");
        try (UserContext.Scope ignored = UserContext.open(new UserContext.User(run.owner, run.owner.equals("admin") ? "admin" : "user"))) {
            MDC.put("requestId", UUID.randomUUID().toString().replace("-", ""));
            WorkDagExecutor.Context context;
            synchronized (this) {
                if (run.status.equals("CANCELLED") || closed) return;
                node.status = "RUNNING"; node.startedAt = System.currentTimeMillis(); node.attempts++;
                if (node.node.role().equals("reviser")) {
                    if (run.revisionTriggered) throw new IllegalStateException("修订上限已用完");
                    run.revisionTriggered = true;
                }
                persist(run); context = context(run, node);
            }
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            if (node.node.role().equals("verifier")) {
                report = verifier.verify(context.draft(), context.evidence());
                result = new WorkDagExecutor.Result("确定性引用质检完成");
            } else {
                result = executor.execute(context); validateResult(result);
                if (node.node.role().equals("reviser")) {
                    // An attempted repair may change unsupported spans, never rewrite already supported claims.
                    if (context.verification() != null) for (CitationVerifier.EvidenceSpan span : context.verification().evidenceSpans())
                        if (span.supported() && !result.output().contains(span.sentence()))
                            throw new IllegalArgumentException("修订不可改变已获支撑的句子");
                    report = verifier.verify(result.output(), context.evidence());
                }
            }
        } catch (Exception error) { failure = error; }
        finally {
            if (previousRequest == null) MDC.remove("requestId"); else MDC.put("requestId", previousRequest);
            synchronized (this) {
                if (node.inFlight) { run.inFlight--; node.inFlight = false; }
                node.executing = false; node.future = null;
                if (!run.status.equals("CANCELLED") && !closed && node.status.equals("RUNNING")) {
                    node.durationMs = elapsed(node.startedAt);
                    if (failure != null || result == null || Thread.currentThread().isInterrupted()) {
                        node.status = "FAILED"; node.error = failure instanceof IOException ? "节点检查点不可写入，执行已停止" : "节点执行未完成，可仅重试失败节点";
                        run.status = "PARTIAL_FAILED";
                    } else {
                        node.status = "SUCCEEDED"; node.output = result.output(); node.evidence = result.evidence(); node.error = null;
                        if (run.plan.pauseAfterNodeIds().contains(node.node.id())) {
                            run.status = REVIEW; run.pausedNodeId = node.node.id(); run.finishedAt = System.currentTimeMillis();
                        }
                        if (node.node.role().equals("verifier")) { run.initialVerification = report; run.verification = report; }
                        if (node.node.role().equals("reviser")) { run.verification = report; run.result = result.output(); }
                        else if (node.node.role().equals("synthesizer")
                                || run.plan.nodes().stream().noneMatch(n -> n.role().equals("synthesizer"))) run.result = result.output();
                    }
                    try { persist(run); } catch (IOException error) { storageFailed(run, node); }
                    projectTrace(run);
                    dispatch(run); // independent safe branches still finish after another branch fails
                } else if (run.status.equals("CANCELLED") && !closed) {
                    if (node.startedAt > 0) node.durationMs = elapsed(node.startedAt);
                    if (run.inFlight == 0) run.finishedAt = System.currentTimeMillis();
                    try { persist(run); } catch (IOException ignored) {
                        // Even if the duration checkpoint fails, the final cancellation must release readers.
                        publish(run);
                    }
                    projectTrace(run);
                }
            }
        }
    }
    private void settle(RunState run) {
        if (run.inFlight != 0 || run.status.equals("CANCELLED")) return;
        if (run.status.equals("RUNNING")) run.status = run.nodes.values().stream()
                .allMatch(n -> DEPENDENCY_COMPLETE.contains(n.status)) ? "SUCCEEDED" : "PARTIAL_FAILED";
        run.finishedAt = System.currentTimeMillis();
        try { persist(run); } catch (IOException error) { run.status = "PARTIAL_FAILED"; run.seq++; publish(run); }
        projectTrace(run);
    }
    private static boolean needsRevision(CitationVerifier.Report report) {
        return report != null && (!report.ungroundedSentences().isEmpty() || !report.invalidCitations().isEmpty()
                || report.evidenceSpans().stream().anyMatch(span -> !span.misboundTableClaims().isEmpty()));
    }
    private WorkDagExecutor.Context context(RunState run, NodeState node) {
        Set<String> ancestorIds = new HashSet<>(); collectAncestors(run, node.node.id(), ancestorIds);
        Map<String, WorkDagExecutor.Result> upstream = new LinkedHashMap<>();
        for (NodeState ancestor : run.nodes.values()) if (ancestorIds.contains(ancestor.node.id()) && ancestor.status.equals("SUCCEEDED"))
            upstream.put(ancestor.node.id(), new WorkDagExecutor.Result(ancestor.output, ancestor.evidence));
        List<CitationVerifier.EvidenceChunk> evidence = evidence(run, ancestorIds);
        String draft = run.nodes.values().stream().filter(n -> n.node.role().equals("synthesizer") && ancestorIds.contains(n.node.id()))
                .map(n -> Objects.toString(n.output, "")).findFirst().orElse("");
        return new WorkDagExecutor.Context(run.owner, run.id, run.prompt, node.node, upstream, evidence, run.verification, draft);
    }
    private void collectAncestors(RunState run, String id, Set<String> found) {
        for (String dependency : run.nodes.get(id).node.dependsOn()) if (found.add(dependency)) collectAncestors(run, dependency, found);
    }
    private List<CitationVerifier.EvidenceChunk> evidence(RunState run, Set<String> included) {
        LinkedHashSet<CitationVerifier.EvidenceChunk> items = new LinkedHashSet<>();
        for (NodeState node : run.nodes.values()) if (node.status.equals("SUCCEEDED") && (included == null || included.contains(node.node.id()))) items.addAll(node.evidence);
        return List.copyOf(items);
    }
    private static void validateResult(WorkDagExecutor.Result result) {
        if (result == null || result.output() == null || result.output().isBlank() || result.output().length() > 40000 || result.evidence().size() > 16)
            throw new IllegalArgumentException("节点产出超过有界限制");
        for (CitationVerifier.EvidenceChunk chunk : result.evidence()) if (chunk == null || chunk.content() == null
                || chunk.content().length() > 16000 || chunk.id() == null || chunk.id().length() > 200
                || chunk.source() == null || chunk.source().length() > 500)
            throw new IllegalArgumentException("证据产出超过有界限制");
    }
    private WorkDagRun snapshot(RunState run) {
        List<WorkDagRun.NodeSnapshot> nodes = run.nodes.values().stream().map(n -> new WorkDagRun.NodeSnapshot(n.node.id(),
                n.node.role(), n.node.dependsOn(), n.status, n.startedAt, n.status.equals("RUNNING") ? elapsed(n.startedAt) : n.durationMs,
                n.attempts, n.output, n.error, n.evidence)).toList();
        return new WorkDagRun(run.id, run.requestId, run.owner, run.prompt, run.plan, run.status, nodes, run.startedAt,
                Math.max(0, (run.finishedAt > 0 ? run.finishedAt : System.currentTimeMillis()) - run.startedAt),
                nodes.stream().mapToLong(WorkDagRun.NodeSnapshot::durationMs).sum(), run.verification, run.initialVerification,
                run.revisionTriggered, run.result, evidence(run, null), run.inFlight, run.seq, run.pausedNodeId, run.reviews);
    }
    private void projectTrace(RunState run) {
        if (traces == null) return;
        List<TaskTraceStore.TimedTaskSpan> intervals = new ArrayList<>();
        for (NodeState node : run.nodes.values()) if (node.startedAt > 0) {
            String kind = switch (node.node.role()) { case "researcher" -> "rag"; case "verifier" -> "verify"; default -> "llm"; };
            intervals.add(new TaskTraceStore.TimedTaskSpan(kind, "dag_" + node.node.role(), node.status, node.startedAt,
                    node.status.equals("RUNNING") ? elapsed(node.startedAt) : node.durationMs, Map.of("attempts", node.attempts)));
        }
        // Replay is a separate operational projection; an unavailable trace ledger never replays model work.
        try { traces.replaceTaskTrace(run.owner, run.id, run.status.equals("PARTIAL_FAILED") ? "FAILED" : run.status, "work", intervals); }
        catch (RuntimeException ignored) { /* The durable owner checkpoint remains authoritative. */ }
    }
    private void storageFailed(RunState run, NodeState node) {
        run.pausedNodeId = null;
        node.status = "FAILED"; node.error = "节点检查点不可写入，执行已停止"; run.status = "PARTIAL_FAILED";
        run.seq++; publish(run);
    }
    private void requireCapacity(String owner) {
        if (runs.values().stream().anyMatch(r -> r.owner.equals(owner) && (r.status.equals("RUNNING") || r.inFlight > 0)))
            throw new IllegalStateException("当前账号已有运行中的 DAG，请先完成或取消");
        if (runs.values().stream().filter(r -> r.status.equals("RUNNING") || r.inFlight > 0).count() >= MAX_ACTIVE)
            throw new IllegalStateException("DAG 有界执行队列已满");
    }
    private RunState owned(String owner, String id) throws IOException {
        authorize(owner);
        if (id == null || !id.matches(UUID_PATTERN)) throw new NoSuchElementException("任务不存在或不可访问");
        checkPath(path(owner, id));
        RunState run = runs.get(key(owner, id));
        if (run == null) throw new NoSuchElementException("任务不存在或不可访问");
        return run;
    }
    private static void authorize(String owner) {
        if (!UserContext.validId(owner) || !UserContext.current().id().equals(owner)) throw new NoSuchElementException("任务不存在或不可访问");
    }
    private void ensureOpen() { if (closed) throw new IllegalStateException("DAG 执行器已关闭"); }
    private static long elapsed(long start) { return Math.max(0, System.currentTimeMillis() - start); }
    private void cancelFuture(RunState run, NodeState node) {
        if (node.future == null) return;
        node.future.cancel(true);
        // FutureTask.done runs at cancellation time even when its callable is still running. Do not
        // release a running slot until execute's finally; a queued cancelled callable never enters it.
        if (!node.executing && node.inFlight) {
            workers.remove((Runnable) node.future); node.inFlight = false; run.inFlight--; node.future = null;
        }
    }
    private static String key(String owner, String id) { return owner + ":" + id; }
    private Path folder(String owner) { return root.resolve(owner).resolve("dag"); }
    private Path path(String owner, String id) { return folder(owner).resolve(id + ".json"); }
    private void persist(RunState run) throws IOException {
        run.seq++;
        Path target = path(run.owner, run.id), temporary = null;
        try {
            checkPath(target); Files.createDirectories(target.getParent()); checkPath(target);
            byte[] bytes = json.writeValueAsBytes(snapshot(run));
            if (bytes.length > MAX_FILE_BYTES) throw new IOException("DAG checkpoint exceeds bound");
            temporary = Files.createTempFile(target.getParent(), ".dag-", ".tmp"); checkPath(temporary);
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes); while (buffer.hasRemaining()) channel.write(buffer); channel.force(true);
            }
            checkPath(target); Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            publish(run);
        } finally {
            if (temporary != null) Files.deleteIfExists(temporary);
        }
    }
    private void restore() throws IOException {
        try (var owners = Files.list(root)) {
            for (Path owner : owners.toList()) {
                if (!UserContext.validId(owner.getFileName().toString())) continue;
                Path directory = owner.resolve("dag"); checkPath(directory);
                if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) continue;
                if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid DAG directory");
                try (var files = Files.list(directory)) {
                    List<Path> checkpoints = files.filter(p -> p.getFileName().toString().matches(UUID_PATTERN + "\\.json")).toList();
                    if (checkpoints.size() > MAX_OWNER_RUNS) throw new IOException("DAG checkpoint count exceeds bound");
                    for (Path file : checkpoints) {
                        checkPath(file);
                        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > MAX_FILE_BYTES) throw new IOException("Invalid DAG checkpoint");
                        WorkDagRun saved;
                        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) { saved = json.readValue(input, WorkDagRun.class); }
                        if (!owner.getFileName().toString().equals(saved.ownerId()) || !file.getFileName().toString().equals(saved.runId() + ".json"))
                            throw new IOException("DAG checkpoint identity mismatch");
                        RunState run = restored(saved); runs.put(key(run.owner, run.id), run);
                        if (saved.status().equals("RUNNING") || saved.activeNodeCount() > 0
                                || saved.nodes().stream().anyMatch(node -> node.status().equals("RUNNING"))) {
                            persist(run); projectTrace(run);
                        }
                    }
                }
            }
        }
    }
    private RunState restored(WorkDagRun saved) throws IOException {
        try {
            if (saved.prompt() == null || saved.prompt().length() > 12000 || saved.requestId() == null
                    || !saved.requestId().matches("[a-zA-Z0-9_-]{1,100}")
                    || !(saved.status().equals("RUNNING") || REVIEW.equals(saved.status()) || TERMINAL_STATUSES.contains(saved.status())))
                throw new IllegalArgumentException();
            saved.plan().validate();
            RunState run = new RunState(saved.runId(), saved.requestId(), saved.ownerId(), saved.prompt(), saved.plan(), saved.startedAt());
            if (saved.seq() < 0) throw new IllegalArgumentException();
            run.seq = saved.seq();
            if (saved.nodes().size() != run.nodes.size()) throw new IllegalArgumentException();
            Set<String> ids = new HashSet<>();
            for (WorkDagRun.NodeSnapshot previous : saved.nodes()) {
                NodeState node = run.nodes.get(previous.id());
                if (node == null || !ids.add(previous.id()) || !node.node.role().equals(previous.role()) || !node.node.dependsOn().equals(previous.dependsOn())
                        || !NODE_STATUSES.contains(previous.status()) || previous.attempts() < 0 || previous.attempts() > 1000)
                    throw new IllegalArgumentException();
                node.status = previous.status(); node.startedAt = previous.startedAt(); node.durationMs = previous.durationMs();
                node.attempts = previous.attempts(); node.output = previous.output(); node.evidence = previous.evidence(); node.error = previous.error();
                if (node.status.equals("SUCCEEDED") && !node.node.role().equals("verifier")) validateResult(new WorkDagExecutor.Result(node.output, node.evidence));
                if (node.status.equals("RUNNING")) { node.status = "FAILED"; node.error = "服务重启中断此节点，可仅重试失败节点"; }
            }
            Set<String> reviewed = new HashSet<>();
            for (var review : saved.reviews()) {
                if (!run.plan.pauseAfterNodeIds().contains(review.nodeId()) || !reviewed.add(review.nodeId())
                        || !"SUCCEEDED".equals(run.nodes.get(review.nodeId()).status) || review.decisionNote().length() > 2000
                        || (!review.approved() && !"CANCELLED".equals(saved.status()))) throw new IllegalArgumentException();
            }
            run.reviews.addAll(saved.reviews());
            run.pausedNodeId = saved.pausedNodeId();
            if (REVIEW.equals(saved.status()) != (run.pausedNodeId != null)) throw new IllegalArgumentException();
            if (run.pausedNodeId != null && (!run.plan.pauseAfterNodeIds().contains(run.pausedNodeId)
                    || reviewed.contains(run.pausedNodeId) || saved.activeNodeCount() != 0
                    || !"SUCCEEDED".equals(run.nodes.get(run.pausedNodeId).status))) throw new IllegalArgumentException();
            if (run.pausedNodeId != null) {
                Set<String> blocked = new HashSet<>();
                blocked.add(run.pausedNodeId);
                for (NodeState node : run.nodes.values()) {
                    if (node.node.dependsOn().stream().anyMatch(blocked::contains)) {
                        if (!"PENDING".equals(node.status) || node.attempts != 0) throw new IllegalArgumentException();
                        blocked.add(node.node.id());
                    }
                }
            }
            for (String gate : run.plan.pauseAfterNodeIds()) {
                if ("SUCCEEDED".equals(run.nodes.get(gate).status) && !reviewed.contains(gate)
                        && !gate.equals(run.pausedNodeId)) throw new IllegalArgumentException();
            }
            run.status = saved.status().equals("RUNNING") ? "PARTIAL_FAILED" : saved.status();
            if (saved.status().equals("RUNNING") && run.nodes.values().stream().noneMatch(n -> n.status.equals("FAILED"))) {
                run.nodes.values().stream().filter(n -> n.status.equals("PENDING") && n.node.dependsOn().stream().allMatch(id -> DEPENDENCY_COMPLETE.contains(run.nodes.get(id).status)))
                        .findFirst().ifPresent(n -> { n.status = "FAILED"; n.error = "服务重启中断调度，可仅重试此节点"; });
            }
            run.finishedAt = saved.startedAt() + Math.max(0, saved.durationMs()); run.result = saved.result();
            run.verification = saved.verification(); run.initialVerification = saved.initialVerification(); run.revisionTriggered = saved.revisionTriggered();
            return run;
        } catch (RuntimeException invalid) { throw new IOException("Invalid DAG checkpoint", invalid); }
    }
    private static void checkPath(Path path) throws IOException {
        Path part = path.toAbsolutePath().normalize().getRoot();
        for (Path component : path.toAbsolutePath().normalize()) {
            part = part.resolve(component);
            if (Files.isSymbolicLink(part)) throw new IOException("Unsafe DAG path");
            if (Files.exists(part, LinkOption.NOFOLLOW_LINKS) && Files.readAttributes(part, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isOther())
                throw new IOException("Unsafe DAG path");
        }
    }
    @Override @PreDestroy public synchronized void close() {
        closed = true; workers.shutdownNow();
        for (RunState run : runs.values()) for (NodeState node : run.nodes.values()) cancelFuture(run, node);
        for (RunState run : runs.values()) for (var subscriber : List.copyOf(run.subscribers)) {
            removeSubscription(run, subscriber);
            subscriber.tryEmitError(new IllegalStateException("DAG 执行器已关闭，请重新查询任务状态"));
        }
        // Drain error/completion delivery before disposing the event workers, so controller permits release.
        eventDelivery.disposeGracefully().subscribe();
        // RUNNING checkpoints intentionally remain RUNNING. On restart they become explicitly retryable,
        // never automatically resubmitted; successful upstream outputs remain durable.
    }
    private static final class NodeState {
        final WorkDagNode node; String status = "PENDING", output, error; long startedAt, durationMs; int attempts;
        List<CitationVerifier.EvidenceChunk> evidence = List.of(); Future<?> future; boolean inFlight, executing;
        NodeState(WorkDagNode node) { this.node = node; }
    }
    private static final class RunState {
        final String id, requestId, owner, prompt; final WorkDagPlan plan; final long startedAt;
        final LinkedHashMap<String, NodeState> nodes = new LinkedHashMap<>(); final Set<String> eligible = new HashSet<>();
        final Set<Sinks.Many<DagEvent>> subscribers = new LinkedHashSet<>();
        final List<WorkDagRun.Review> reviews = new ArrayList<>();
        String pausedNodeId;
        String status = "RUNNING", result; long finishedAt, seq; int inFlight; boolean revisionTriggered;
        CitationVerifier.Report verification, initialVerification;
        RunState(String id, String requestId, String owner, String prompt, WorkDagPlan plan, long startedAt) {
            this.id = id; this.requestId = requestId; this.owner = owner; this.prompt = prompt; this.plan = plan; this.startedAt = startedAt;
            for (WorkDagNode node : plan.validate()) { nodes.put(node.id(), new NodeState(node)); eligible.add(node.id()); }
        }
    }
}
