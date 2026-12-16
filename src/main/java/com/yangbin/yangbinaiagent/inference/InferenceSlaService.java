package com.yangbin.yangbinaiagent.inference;

import com.yangbin.yangbinaiagent.governance.TaskTraceStore.TraceRecord;
import com.yangbin.yangbinaiagent.runtime.AgentEventBus;
import com.yangbin.yangbinaiagent.runtime.AgentRuntimeEvent;
import com.yangbin.yangbinaiagent.runtime.AgentRuntimeEvent.*;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@Service
public final class InferenceSlaService {
    public record Bucket(Workspace workspace, String modelHash, int sampleCount, int ttftSampleCount,
                         Long ttftP50Ms, Long ttftP95Ms, long e2eP50Ms, long e2eP95Ms,
                         long prefixSampleCount, Double prefixCacheHitRate, long slaBreachCount) {}
    public record Snapshot(PromptPrefixPlanner.Stats prefixCache, List<Bucket> buckets) {}
    public record Observation(Workspace workspace, String modelHash, Boolean prefixHit) {}
    private record Sample(Long ttft, long e2e, Boolean hit, boolean breach) {}
    private final Map<String, Map<Key, Deque<Sample>>> accounts = new ConcurrentHashMap<>();
    private record Key(Workspace workspace, String modelHash) {}
    private final PromptPrefixPlanner planner;
    private final AgentEventBus bus;
    private final long ttftLimit, e2eLimit;

    public InferenceSlaService(PromptPrefixPlanner planner, AgentEventBus bus,
                               @Value("${app.inference.ttft-sla-ms:1500}") long ttftLimit,
                               @Value("${app.inference.e2e-sla-ms:15000}") long e2eLimit) {
        if (ttftLimit < 0 || e2eLimit < 0) throw new IllegalArgumentException("Invalid SLA");
        this.planner = planner;
        this.bus = bus;
        this.ttftLimit = ttftLimit;
        this.e2eLimit = e2eLimit;
    }

    /** Called after admission. Never flatten/replay the dynamic, possibly multimodal, message history. */
    public Observation observe(String owner, String model, Prompt prompt) {
        Workspace workspace = Workspace.CHAT;
        var schemas = new TreeMap<String, String>();
        if (prompt.getOptions() instanceof ToolCallingChatOptions tools) {
            if (tools.getToolCallbacks() != null) for (var callback : tools.getToolCallbacks()) {
                var tool = callback.getToolDefinition();
                schemas.put(tool.name(), tool.description() + "\n" + tool.inputSchema());
            }
            if (tools.getToolNames() != null) for (String name : tools.getToolNames()) schemas.putIfAbsent(name, "named");
            if (!schemas.isEmpty()) workspace = Workspace.AGENT;
        }
        var system = new StringJoiner("\n");
        for (var message : prompt.getInstructions()) {
            if (!(message instanceof SystemMessage)) break;
            system.add(message.getText());
            if ("work".equals(message.getMetadata().get("inferenceWorkspace"))) workspace = Workspace.WORK;
        }
        Boolean hit = null;
        try {
            hit = planner.plan(owner, model, new PromptPrefixPlanner.Stable(system.toString(), schemas, null, null),
                    new PromptPrefixPlanner.Volatile(null, null, null, null, null)).prefixHit();
        } catch (IllegalArgumentException unstable) { /* Unknown prefix eligibility is not a miss. */ }
        return new Observation(workspace, PromptPrefixPlanner.hash(model), hit);
    }

    /** Use the just-persisted, sanitized trace (including upstream spans); no WAL reread or duplicate trace. */
    public void record(TraceRecord trace, Observation observation) {
        Workspace workspace = switch (trace.taskType()) {
            case "work" -> Workspace.WORK;
            case "coding" -> Workspace.CODING;
            case "agent" -> Workspace.AGENT;
            default -> observation == null ? Workspace.CHAT : observation.workspace();
        };
        String modelHash = observation == null ? PromptPrefixPlanner.hash(trace.model()) : observation.modelHash();
        if (!UserContext.validId(trace.ownerId()) || !modelHash.matches("[a-f0-9]{16}") || workspace == null
                || trace.durationMs() < 0 || trace.ttftMs() != null && trace.ttftMs() < 0)
            throw new IllegalArgumentException("Invalid measurement");
        boolean breach = trace.durationMs() > e2eLimit || trace.ttftMs() != null && trace.ttftMs() > ttftLimit;
        var buckets = accounts.computeIfAbsent(trace.ownerId(), ignored -> new ConcurrentHashMap<>());
        var sample = new Sample(trace.ttftMs(), trace.durationMs(), observation == null ? null : observation.prefixHit(), breach);
        buckets.compute(new Key(workspace, modelHash), (key, existing) -> {
            var window = existing == null ? new ArrayDeque<Sample>() : existing;
            synchronized (window) {
                if (window.size() == 256) window.removeFirst();
                window.addLast(sample);
            }
            return window;
        });
        if (breach) {
            var metrics = new HashMap<String, Object>();
            metrics.put("durationMs", trace.durationMs());
            if (trace.ttftMs() != null) metrics.put("ttftMs", trace.ttftMs());
            bus.publish(new AgentRuntimeEvent(null, trace.traceId(), Objects.requireNonNullElse(trace.requestId(), trace.traceId()),
                    trace.ownerId(), workspace, Stage.TELEMETRY, EventType.INFERENCE_SLA_BREACH, Status.valueOf(trace.status()),
                    System.currentTimeMillis(), metrics));
        }
    }

    public Snapshot snapshot(String owner) {
        var stats = planner.stats(owner);
        var buckets = accounts.getOrDefault(owner, Map.of()).entrySet().stream()
                .map(entry -> summarize(entry.getKey(), entry.getValue()))
                .sorted(Comparator.comparing(Bucket::workspace).thenComparing(Bucket::modelHash)).toList();
        return new Snapshot(stats, buckets);
    }
    private static Bucket summarize(Key key, Deque<Sample> window) {
        List<Sample> rows;
        synchronized (window) { rows = List.copyOf(window); }
        var ttft = rows.stream().map(Sample::ttft).filter(Objects::nonNull).sorted().toList();
        var e2e = rows.stream().map(Sample::e2e).sorted().toList();
        long eligible = rows.stream().filter(s -> s.hit != null).count();
        long hits = rows.stream().filter(s -> Boolean.TRUE.equals(s.hit)).count();
        return new Bucket(key.workspace, key.modelHash, rows.size(), ttft.size(), percentile(ttft, 50), percentile(ttft, 95),
                percentile(e2e, 50), percentile(e2e, 95), eligible, eligible == 0 ? null : (double) hits / eligible,
                rows.stream().filter(Sample::breach).count());
    }
    private static Long percentile(List<Long> sorted, int p) {
        return sorted.isEmpty() ? null : sorted.get((sorted.size() * p - 1) / 100);
    }
}
