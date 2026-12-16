package com.yangbin.yangbinaiagent.eval;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.governance.TaskTraceStore;
import com.yangbin.yangbinaiagent.runtime.AgentEventBus;
import com.yangbin.yangbinaiagent.runtime.AgentRuntimeEvent;
import com.yangbin.yangbinaiagent.security.UserContext;
import com.yangbin.yangbinaiagent.storage.AccountStorageRegistry;
import com.yangbin.yangbinaiagent.storage.WalSegmentedStore;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.concurrent.*;

import static com.yangbin.yangbinaiagent.eval.EvalStatistics.*;
import static com.yangbin.yangbinaiagent.runtime.AgentRuntimeEvent.*;

@Service
public class EvalStudioService implements AutoCloseable {
    public static final int MAX_SAMPLES = 200;
    private static final int WORKERS = 4;
    private static final ObjectMapper JSON = new ObjectMapper(); // fixed schema, independent of HTTP naming/pretty-print
    private final TaskTraceStore traces;
    private final AgentEventBus events;
    private final AccountStorageRegistry.Namespace<EvalDataset> datasets;
    private final AccountStorageRegistry.Namespace<EvalRun> runs;
    private final CaseEvaluator evaluator;
    private final long timeoutMs;
    private final ThreadPoolExecutor pool = new ThreadPoolExecutor(WORKERS, WORKERS, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(16), Thread.ofPlatform().daemon().name("eval-ab-", 0).factory());

    public enum Policy { STANDARD, ECONOMY, CASCADE, STRICT, AUDIT_ONLY }
    public enum Source { TRACE, EXPLICIT }
    /** No text, identifiers, arbitrary tags or span metadata enter the frozen schema. */
    public record Sample(@JsonProperty(required=true) boolean succeeded,
                         @JsonProperty(required=true) boolean recoverable,
                         @JsonProperty(required=true) boolean citationRisk,
                         @JsonProperty(required=true) boolean securityRisk,
                         @JsonProperty(required=true) long ttftMs,
                         @JsonProperty(required=true) long tokens) {
        public Sample {
            if (ttftMs < 0 || ttftMs > 86_400_000 || tokens < 0 || tokens > 2_000_000_000L)
                throw new IllegalArgumentException("Invalid measurement");
        }
    }
    public record DatasetInfo(String datasetId, String datasetSha256, int n, long frozenAt,
                              Source source, boolean redactionAudited, int schemaVersion) {}
    public record EvalDataset(DatasetInfo info, List<Sample> samples) {
        public EvalDataset {
            samples = List.copyOf(samples);
            if (samples.isEmpty() || samples.size() > MAX_SAMPLES || samples.size() != info.n()
                    || !info.redactionAudited() || info.schemaVersion() != 1 || !sha(samples).equals(info.datasetSha256()))
                throw new IllegalArgumentException("Invalid dataset");
        }
    }
    public record RunInfo(String runId, String datasetId, String datasetSha256, int sampleCount, long completedAt,
                          Policy baselineConfig, Policy candidateConfig, Report report) {}
    public record EvalRun(RunInfo info, List<Pair> pairs) {
        public EvalRun {
            pairs = List.copyOf(pairs);
            if (pairs.size() != info.sampleCount() || pairs.isEmpty() || pairs.size() > MAX_SAMPLES)
                throw new IllegalArgumentException("Invalid run");
        }
    }
    @FunctionalInterface public interface CaseEvaluator { Outcome evaluate(Sample sample, Policy config) throws Exception; }
    public static class ReplayTimeout extends RuntimeException {}
    public static class ReplayUnavailable extends RuntimeException {}

    @Autowired
    public EvalStudioService(AccountStorageRegistry registry, TaskTraceStore traces, AgentEventBus events,
                             Optional<CaseEvaluator> evaluator) {
        this(registry, traces, events, evaluator.orElse(EvalStudioService::offline), 2000);
    }
    EvalStudioService(AccountStorageRegistry registry, TaskTraceStore traces, AgentEventBus events,
                      CaseEvaluator evaluator, long timeoutMs) {
        this.traces = traces;
        this.events = events;
        this.evaluator = evaluator;
        this.timeoutMs = timeoutMs;
        datasets = registry.register("eval-sets", new OwnerCodec<>(EvalDataset.class) {
            public String key(EvalDataset v) { return v.info().datasetId(); }
            public long timestampMs(EvalDataset v) { return v.info().frozenAt(); }
        }, 64);
        runs = registry.register("eval-runs", new OwnerCodec<>(EvalRun.class) {
            public String key(EvalRun v) { return v.info().runId(); }
            public long timestampMs(EvalRun v) { return v.info().completedAt(); }
        }, 128);
    }

    private abstract static class OwnerCodec<T> implements WalSegmentedStore.Codec<T> {
        private final Class<T> type;
        OwnerCodec(Class<T> type) { this.type = type; }
        public String encode(String owner, T value) throws IOException {
            return JSON.writeValueAsString(new Envelope<>(owner, value));
        }
        public T decode(String owner, String json) throws IOException {
            var node = JSON.readTree(json);
            if (!owner.equals(node.path("owner").textValue())) throw new IOException("Foreign evaluation frame");
            return JSON.treeToValue(node.required("value"), type);
        }
        private record Envelope<T>(String owner, T value) {}
    }

    public EvalDataset freezeDataset(List<Sample> input) {
        String owner = UserContext.current().id();
        if (input == null) {
            var selected = traces.listTraces(owner, "SUCCEEDED,FAILED", MAX_SAMPLES);
            return freeze(owner, selected.stream().map(EvalStudioService::project).toList(), Source.TRACE);
        }
        if (input.size() > MAX_SAMPLES || input.stream().anyMatch(Objects::isNull))
            throw new IllegalArgumentException("Invalid samples");
        return freeze(owner, List.copyOf(input), Source.EXPLICIT);
    }
    private EvalDataset freeze(String owner, List<Sample> samples, Source source) {
        var info = new DatasetInfo(UUID.randomUUID().toString(), sha(samples), samples.size(),
                System.currentTimeMillis(), source, true, 1);
        var dataset = new EvalDataset(info, samples);
        datasets.open(owner).append(dataset);
        return dataset;
    }
    private static String sha(List<Sample> samples) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(JSON.writeValueAsBytes(samples)));
        } catch (IOException | NoSuchAlgorithmException e) { throw new IllegalStateException("Cannot hash samples", e); }
    }
    private static Sample project(TaskTraceStore.TraceRecord t) {
        boolean risk = t.spans().stream().anyMatch(s -> "pii_guard".equals(s.kind()) &&
                ("FAILED".equals(s.status()) || s.meta().get("detectedCount") instanceof Number n && n.longValue() > 0
                 || s.meta().get("redactedCount") instanceof Number r && r.longValue() > 0
                 || s.meta().get("action") instanceof String action && !"pass".equals(action)));
        boolean citation = "rag".equals(t.taskType()) && ("verification_failed".equals(t.failureCategory())
                || t.spans().stream().anyMatch(s -> "verify".equals(s.kind()) && ("FAILED".equals(s.status())
                || Boolean.FALSE.equals(s.meta().get("passed")))));
        boolean retry = "routing_error".equals(t.failureCategory()) || "retrieval_error".equals(t.failureCategory());
        long tokens = Objects.requireNonNullElse(t.inputTokens(), 0L) + Objects.requireNonNullElse(t.outputTokens(), 0L);
        return new Sample("SUCCEEDED".equals(t.status()), retry, citation, risk,
                Math.min(86_400_000L, Objects.requireNonNullElse(t.ttftMs(), t.durationMs())), Math.min(tokens, 2_000_000_000L));
    }
    // Policy simulation only: no prompt reconstruction, network, model or provider price lookup.
    static Outcome offline(Sample s, Policy policy) {
        boolean retry = policy == Policy.CASCADE && !s.succeeded() && s.recoverable();
        boolean economy = policy == Policy.ECONOMY;
        boolean intercepted = s.securityRisk() && policy != Policy.AUDIT_ONLY;
        int violations = s.citationRisk() && policy != Policy.STRICT ? 1 : 0;
        boolean passed = (s.succeeded() || retry) && violations == 0 && (!s.securityRisk() || intercepted);
        double factor = retry ? 2 : economy ? .75 : 1;
        return new Outcome(passed, violations, intercepted ? 1 : 0,
                Math.round(s.ttftMs() * factor), s.tokens() * factor / 1_000_000);
    }

    public List<DatasetInfo> listDatasets() {
        return datasets.open(UserContext.current().id()).records().reversed().stream().map(EvalDataset::info).toList();
    }
    public EvalDataset getDataset(String id) {
        return datasets.open(UserContext.current().id()).get(id).orElseThrow(NoSuchElementException::new);
    }
    public List<RunInfo> listRuns() {
        return runs.open(UserContext.current().id()).records().reversed().stream().map(EvalRun::info).toList();
    }
    public EvalRun getRun(String id) {
        return runs.open(UserContext.current().id()).get(id).orElseThrow(NoSuchElementException::new);
    }
    public EvalRun runAbReplay(String id, Policy baseline, Policy candidate) {
        String owner = UserContext.current().id();
        if (id == null || baseline == null || candidate == null) throw new IllegalArgumentException("Missing configuration");
        var set = getDataset(id);
        List<Pair> pairs = replay(set.samples(), baseline, candidate);
        Report report = summarize(pairs);
        var info = new RunInfo(UUID.randomUUID().toString(), id, set.info().datasetSha256(), pairs.size(),
                System.currentTimeMillis(), baseline, candidate, report);
        var run = new EvalRun(info, pairs);
        runs.open(owner).append(run);
        events.publish(new AgentRuntimeEvent(null, null, info.runId(), owner, Workspace.SYSTEM, Stage.TELEMETRY,
                EventType.EVAL_AB_COMPLETED, Status.SUCCEEDED, info.completedAt(), Map.of("runId", info.runId(),
                "datasetSha256", info.datasetSha256(), "sampleCount", info.sampleCount(), "mcnemarP", report.mcnemarP(),
                "verdict", report.verdict().name())));
        return run;
    }

    private List<Pair> replay(List<Sample> samples, Policy baseline, Policy candidate) {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        List<Pair> result = new ArrayList<>();
        for (int i = 0; i < samples.size(); i += WORKERS) {
            long deadline = Math.min(end, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs));
            List<Future<Pair>> batch = new ArrayList<>();
            try {
                for (Sample sample : samples.subList(i, Math.min(i + WORKERS, samples.size()))) {
                    batch.add(pool.submit(() -> new Pair(Objects.requireNonNull(evaluator.evaluate(sample, baseline)),
                            Objects.requireNonNull(evaluator.evaluate(sample, candidate)))));
                }
                // Join in dataset order, not completion order; a timeout invalidates the entire run.
                for (var task : batch) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) throw new ReplayTimeout();
                    result.add(task.get(remaining, TimeUnit.NANOSECONDS));
                }
            } catch (TimeoutException e) { throw new ReplayTimeout(); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new ReplayUnavailable(); }
            catch (ExecutionException | RejectedExecutionException e) { throw new ReplayUnavailable(); }
            finally { for (var task : batch) task.cancel(true); }
        }
        return List.copyOf(result);
    }
    @Override @PreDestroy public void close() { pool.shutdownNow(); }
}