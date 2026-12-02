package com.yangbin.yangbinaiagent.governance;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.router.SmartRouterClient;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Clock;
import java.util.*;

/** Content-free, owner-scoped operational replay. Arbitrary text is never accepted as span metadata. */
@Service
public class TaskTraceStore {
    public record TraceSpan(String spanId, String kind, String name, String status, long offsetMs,
                            long durationMs, Map<String,Object> meta) {}
    public record TraceRecord(String traceId, String requestId, String ownerId, String taskType, String status,
                              long startedAt, long durationMs, String provider, String model, Long inputTokens,
                              Long outputTokens, Long ttftMs, Double tpotMs, Double routerLatencyMs, String routerTier,
                              String failureCategory, List<TraceSpan> spans) {}
    private record TimedSpan(long startedAt, TraceSpan span) {}
    private static final Set<String> KINDS = Set.of("router", "rag", "memory", "llm", "tool", "verify", "vision", "visual_check");
    private static final Set<String> STATUSES = Set.of("RUNNING", "SUCCEEDED", "FAILED", "CANCELLED", "UNKNOWN");
    private static final Set<String> TIERS = Set.of("local", "flash", "pro", "unknown", "abstain",
            "mm_ocr_text", "mm_local_vlm", "mm_cloud_vlm");
    private static final Set<String> MODES = Set.of("DENSE_ONLY", "BM25_ONLY", "HYBRID_RRF", "HYBRID_RRF_RERANK");
    private static final Set<String> VISION_MODES = Set.of("native_vision", "ocr_fallback", "preview_only");
    private static final Set<String> MODELS = Set.of("custom", "fixture", "gpt-4o", "gpt-4o-mini", "gpt-4.1", "gpt-4.1-mini",
            "gpt-4.1-nano", "gpt-5", "gpt-5-mini", "gpt-5-nano", "gpt-5.1", "gpt-5.2", "gpt-5.4", "gpt-5.5",
            "gpt-6-astra", "gpt-6.1-sol", "o1", "o3", "o3-mini", "o4-mini", "deepseek-chat", "deepseek-reasoner",
            "deepseek-flash", "deepseek-v4-pro", "deepseek-v4-flash", "deepseek-v4.1-flash-1017", "deepseek-v4-pro-0813",
            "Qwen/Qwen3-4B", "Qwen/Qwen2.5-VL-7B-Instruct", "ocr+deepseek-v4.1-flash-1017",
            "claude-sonnet-4-6", "claude-opus-4-6", "claude-opus-4-5", "gemini-2.5-flash", "gemini-2.5-pro");
    private static final Set<String> COUNTERS = Set.of("durationMs", "latencyMs", "hitCount", "inputTokens", "outputTokens",
            "ttftMs", "tpotMs", "count", "attempts", "toolCount", "passedCount", "failedCount",
            "imageCount", "resizedCount", "estimatedVisionTokens", "totalBytes", "maxWidth", "maxHeight", "preprocessMs",
            "overflowCount", "consoleErrorCount", "brokenImageCount");
    private static final long MAX_DURATION = 86_400_000L, MAX_FILE_BYTES = 16 * 1024 * 1024;
    private final ObjectMapper json;
    private final Path root;
    private final Clock clock;
    // Key includes owner: identical gateway IDs from different accounts never share spans.
    private final Map<String,List<TimedSpan>> pending = new LinkedHashMap<>(64, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String,List<TimedSpan>> entry) { return size() > 512; }
    };

    @Autowired
    public TaskTraceStore(ObjectMapper json, @Value("${app.governance.dir:tmp/governance}") String dir) {
        this(json, Path.of(dir), Clock.systemUTC());
    }
    public TaskTraceStore(ObjectMapper json, Path root, Clock clock) {
        this.json = json; this.root = root.toAbsolutePath().normalize(); this.clock = clock;
        try { checkPath(this.root); Files.createDirectories(this.root); checkPath(this.root); }
        catch (Exception ex) { throw new IllegalStateException("Trace directory unavailable"); }
    }

    public synchronized void recordSpan(String owner, String requestId, String kind, String name, String status,
                                        long durationMs, Map<String,Object> meta) {
        requireOwner(owner);
        if (!validId(requestId)) throw new IllegalArgumentException("Invalid trace request ID");
        if (!KINDS.contains(Objects.toString(kind, ""))) throw new IllegalArgumentException("Invalid trace span kind");
        long duration = duration(durationMs), now = clock.millis();
        pending.entrySet().removeIf(e -> e.getValue().isEmpty() || now - e.getValue().getLast().startedAt() > MAX_DURATION);
        var spans = pending.computeIfAbsent(owner + ":" + requestId, key -> new ArrayList<>());
        if (spans.size() >= 128) return;
        // Timestamp is retained until completion, so sequential and overlapping spans keep their actual offsets.
        spans.add(new TimedSpan(Math.max(0, now - duration), new TraceSpan(UUID.randomUUID().toString(), kind,
                safeName(kind, name), status(status), 0, duration, metadata(meta))));
    }

    public synchronized TraceRecord completeTrace(String owner, ModelGovernance.Event event, String taskType,
                                                   String routerTier, String failureCategory) {
        requireOwner(owner); Objects.requireNonNull(event, "event");
        if (!validId(event.traceId())) throw new IllegalArgumentException("Invalid trace ID");
        String request = validId(event.requestId()) ? event.requestId() : null;
        String key = request == null ? null : owner + ":" + request;
        var timed = new ArrayList<>(key == null ? List.<TimedSpan>of() : pending.getOrDefault(key, List.of()));
        long modelStart = Math.max(0, event.startedAt()), modelDuration = duration(event.durationMs());
        Double routerLatency = scalar(event.routerLatencyMs());
        if (routerLatency != null && timed.stream().noneMatch(s -> s.span().kind().equals("router"))) {
            long routerDuration = duration(Math.round(routerLatency));
            timed.add(new TimedSpan(Math.max(0, modelStart - routerDuration), new TraceSpan(UUID.randomUUID().toString(),
                    "router", "routing", "SUCCEEDED", 0, routerDuration, Map.of("latencyMs", routerLatency))));
        }
        Map<String,Object> llmMeta = new LinkedHashMap<>();
        put(llmMeta, "ttftMs", counter(event.ttftMs())); put(llmMeta, "tpotMs", scalar(event.tpotMs()));
        put(llmMeta, "inputTokens", counter(event.inputTokens())); put(llmMeta, "outputTokens", counter(event.outputTokens()));
        timed.add(new TimedSpan(modelStart, new TraceSpan(UUID.randomUUID().toString(), "llm", "generation",
                status(event.status()), 0, modelDuration, Collections.unmodifiableMap(llmMeta))));
        long start = timed.stream().mapToLong(TimedSpan::startedAt).min().orElse(modelStart);
        long end = timed.stream().mapToLong(s -> s.startedAt() + s.span().durationMs()).max().orElse(modelStart);
        timed.sort(Comparator.comparingLong(TimedSpan::startedAt));
        var spans = timed.stream().map(s -> new TraceSpan(s.span().spanId(), s.span().kind(), s.span().name(),
                s.span().status(), s.startedAt() - start, s.span().durationMs(), s.span().meta())).toList();
        String tier = enumValue(routerTier, TIERS, "unknown");
        if (tier.equals("unknown")) tier = spans.stream().filter(s -> s.kind().equals("router"))
                .map(s -> enumValue(s.meta().get("tier"), TIERS, "unknown")).findFirst().orElse("unknown");
        String task = safeTask(taskType);
        if (task.equals("model_call")) task = spans.stream().filter(s -> s.kind().equals("router"))
                .map(s -> safeTask(Objects.toString(s.meta().get("intent"), "model_call"))).findFirst().orElse(task);
        var trace = new TraceRecord(event.traceId(), request, owner, task, status(event.status()), start, end - start,
                safeProvider(event.provider()), safeModel(event.model()), counter(event.inputTokens()), counter(event.outputTokens()),
                counter(event.ttftMs()), scalar(event.tpotMs()), routerLatency, tier, failure(event.status(), failureCategory), spans);
        var records = read(owner);
        records.removeIf(r -> r.traceId().equals(trace.traceId())); records.add(trace);
        records.sort(Comparator.comparingLong(TraceRecord::startedAt));
        if (records.size() > 200) records = new ArrayList<>(records.subList(records.size() - 200, records.size()));
        write(owner, records);
        if (key != null) pending.remove(key);
        return trace;
    }

    /** Finish a Coding tool trace without inventing a model call, token count or provider measurement. */
    public synchronized TraceRecord completeTaskTrace(String owner, String requestId, String taskStatus) {
        requireOwner(owner);
        if (!validId(requestId)) throw new IllegalArgumentException("Invalid trace request ID");
        String key = owner + ":" + requestId;
        var timed = new ArrayList<>(pending.getOrDefault(key, List.of()));
        long start = timed.stream().mapToLong(TimedSpan::startedAt).min().orElse(clock.millis());
        long end = timed.stream().mapToLong(s -> s.startedAt() + s.span().durationMs()).max().orElse(start);
        timed.sort(Comparator.comparingLong(TimedSpan::startedAt));
        var spans = timed.stream().map(s -> new TraceSpan(s.span().spanId(), s.span().kind(), s.span().name(),
                s.span().status(), s.startedAt() - start, s.span().durationMs(), s.span().meta())).toList();
        var record = new TraceRecord(requestId, requestId, owner, "coding", status(taskStatus), start, end - start,
                "custom", "custom", null, null, null, null, null, "unknown", failure(taskStatus, null), spans);
        var records = read(owner); records.removeIf(r -> r.traceId().equals(requestId)); records.add(record);
        records.sort(Comparator.comparingLong(TraceRecord::startedAt));
        if (records.size() > 200) records = new ArrayList<>(records.subList(records.size() - 200, records.size()));
        write(owner, records); pending.remove(key); return record;
    }

    public synchronized List<TraceRecord> listTraces(String owner, String statusFilter, int limit) {
        var records = read(owner); Collections.reverse(records);
        Set<String> filters = new HashSet<>();
        if (statusFilter != null && !statusFilter.isBlank()) {
            if (Set.of("abnormal", "异常").contains(statusFilter)) filters.addAll(Set.of("FAILED", "UNKNOWN", "CANCELLED"));
            else for (String item : statusFilter.toUpperCase(Locale.ROOT).split(",")) {
                if (!STATUSES.contains(item.strip())) throw new IllegalArgumentException("Invalid trace status filter");
                filters.add(item.strip());
            }
        }
        return records.stream().filter(r -> filters.isEmpty() || filters.contains(r.status()))
                .limit(limit <= 0 ? 50 : Math.min(200, limit)).toList();
    }
    public synchronized TraceRecord getTrace(String owner, String traceId) {
        requireOwner(owner);
        if (!validId(traceId)) throw new IllegalArgumentException("Trace not found");
        return read(owner).stream().filter(t -> t.traceId().equals(traceId)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Trace not found"));
    }
    public synchronized Map<String,Object> exportEvalCase(String owner, String traceId) {
        TraceRecord t = getTrace(owner, traceId);
        Map<String,Object> result = new LinkedHashMap<>();
        result.put("schemaVersion", "yangbin-eval-case-v1"); result.put("exportedAt", clock.instant().toString());
        result.put("traceId", t.traceId()); result.put("requestId", t.requestId()); result.put("taskType", t.taskType());
        result.put("status", t.status()); result.put("failureCategory", t.failureCategory()); result.put("provider", t.provider());
        result.put("model", t.model()); result.put("durationMs", t.durationMs()); result.put("ttftMs", t.ttftMs());
        result.put("tpotMs", t.tpotMs()); result.put("inputTokens", t.inputTokens()); result.put("outputTokens", t.outputTokens());
        result.put("spans", t.spans()); result.put("redacted", true);
        return Collections.unmodifiableMap(result);
    }

    private ArrayList<TraceRecord> read(String owner) {
        Path file = file(owner); var result = new ArrayList<TraceRecord>();
        try {
            checkPath(file);
            if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return result;
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > MAX_FILE_BYTES) throw new IllegalStateException();
            try (BufferedReader reader = new BufferedReader(new java.io.InputStreamReader(Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.isBlank()) continue;
                    if (line.length() > 128 * 1024 || result.size() >= 200) throw new IllegalStateException();
                    TraceRecord record = json.readValue(line, TraceRecord.class);
                    if (!owner.equals(record.ownerId()) || !validId(record.traceId())) throw new IllegalStateException();
                    // Re-sanitize disk data as well: edited files cannot expose arbitrary content through the API.
                    result.add(sanitize(record));
                }
            }
            return result;
        } catch (Exception ex) { throw new IllegalStateException("Trace storage unavailable"); }
    }
    private void write(String owner, List<TraceRecord> records) {
        Path file = file(owner), temporary = null;
        try {
            checkPath(file); Files.createDirectories(file.getParent()); checkPath(file);
            temporary = Files.createTempFile(file.getParent(), ".traces-", ".tmp");
            try (var writer = Files.newBufferedWriter(temporary, StandardCharsets.UTF_8, LinkOption.NOFOLLOW_LINKS)) {
                for (TraceRecord record : records) { writer.write(json.writeValueAsString(record)); writer.newLine(); }
            }
            checkPath(file);
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception ex) { throw new IllegalStateException("Trace storage unavailable"); }
        finally { if (temporary != null) try { Files.deleteIfExists(temporary); } catch (Exception ignored) {} }
    }
    private Path file(String owner) { requireOwner(owner); return root.resolve(owner).resolve("traces.jsonl"); }
    private static void checkPath(Path path) throws java.io.IOException {
        Path part = path.getRoot();
        for (Path component : path) {
            part = part.resolve(component);
            if (Files.isSymbolicLink(part)) throw new java.io.IOException("Unsafe trace path");
            if (Files.exists(part, LinkOption.NOFOLLOW_LINKS)) {
                var attributes = Files.readAttributes(part, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attributes.isOther()) throw new java.io.IOException("Unsafe trace path");
            }
        }
    }
    private static TraceRecord sanitize(TraceRecord t) {
        var spans = new ArrayList<TraceSpan>();
        if (t.spans() != null) for (TraceSpan s : t.spans()) {
            if (spans.size() >= 130) break;
            if (s == null || !KINDS.contains(Objects.toString(s.kind(), ""))) continue;
            spans.add(new TraceSpan(validId(s.spanId()) ? s.spanId() : UUID.randomUUID().toString(), s.kind(), safeName(s.kind(), s.name()),
                    status(s.status()), duration(s.offsetMs()), duration(s.durationMs()), metadata(s.meta())));
        }
        return new TraceRecord(t.traceId(), validId(t.requestId()) ? t.requestId() : null, t.ownerId(), safeTask(t.taskType()),
                status(t.status()), Math.max(0, t.startedAt()), duration(t.durationMs()), safeProvider(t.provider()), safeModel(t.model()),
                counter(t.inputTokens()), counter(t.outputTokens()), counter(t.ttftMs()), scalar(t.tpotMs()), scalar(t.routerLatencyMs()),
                enumValue(t.routerTier(), TIERS, "unknown"), failure(t.status(), t.failureCategory()), List.copyOf(spans));
    }
    private static Map<String,Object> metadata(Map<String,Object> source) {
        var safe = new LinkedHashMap<String,Object>();
        if (source == null) return Map.of();
        for (String key : COUNTERS) {
            Object value = source.get(key);
            if (value instanceof Number n && Double.isFinite(n.doubleValue()) && n.doubleValue() >= 0 && n.doubleValue() <= 1_000_000_000_000L) {
                if (n instanceof Float || n instanceof Double) safe.put(key, n.doubleValue());
                else safe.put(key, n.longValue());
            }
        }
        for (String key : List.of("shadowOnly", "applied", "fallback", "passed")) if (source.get(key) instanceof Boolean b) safe.put(key, b);
        if (source.get("engine") instanceof String engine && Set.of("static_dom_audit", "browser_dom_audit").contains(engine)) safe.put("engine", engine);
        if (source.get("phase") instanceof String phase && Set.of("before", "after").contains(phase)) safe.put("phase", phase);
        if (source.get("viewports") instanceof List<?> widths && widths.size() <= 8) {
            var values = widths.stream().filter(v -> v instanceof Number n && n.doubleValue() == n.intValue() && n.intValue() >= 240 && n.intValue() <= 4096)
                    .map(v -> ((Number) v).intValue()).distinct().sorted().toList();
            if (!values.isEmpty()) safe.put("viewports", values);
        }
        if (source.containsKey("tier")) safe.put("tier", enumValue(source.get("tier"), TIERS, "unknown"));
        if (source.containsKey("intent")) {
            String intent = Objects.toString(source.get("intent"), "");
            safe.put("intent", SmartRouterClient.INTENTS.contains(intent) || SmartRouterClient.MULTIMODAL_INTENTS.contains(intent) ? intent : "unknown");
        }
        if (source.containsKey("modality")) safe.put("modality", enumValue(source.get("modality"), Set.of("text", "multimodal"), "unknown"));
        if (source.containsKey("retrievalMode")) safe.put("retrievalMode", enumValue(source.get("retrievalMode"), MODES, "UNKNOWN"));
        if (source.get("mode") instanceof String mode && VISION_MODES.contains(mode)) safe.put("mode", mode);
        return Collections.unmodifiableMap(safe);
    }
    private static void requireOwner(String owner) { if (!UserContext.validId(owner)) throw new IllegalArgumentException("Invalid trace owner"); }
    private static boolean validId(String value) { return value != null && value.matches("(?i)([a-f0-9]{32}|[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12})"); }
    private static String enumValue(Object value, Set<String> allowed, String fallback) { return value instanceof String s && allowed.contains(s) ? s : fallback; }
    private static String status(String value) { return enumValue(value, STATUSES, "UNKNOWN"); }
    private static String safeTask(String value) { return Set.of("model_call", "chat", "coding", "rag", "agent", "work", "analysis").contains(Objects.toString(value, "")) || SmartRouterClient.INTENTS.contains(Objects.toString(value, "")) || SmartRouterClient.MULTIMODAL_INTENTS.contains(Objects.toString(value, "")) ? value : "model_call"; }
    private static String safeName(String kind, String name) {
        return Set.of("routing", "retrieval", "generation", "recall", "store", "tool_call", "verification", "citation_check").contains(Objects.toString(name, "")) ? name : kind;
    }
    private static String safeProvider(String value) { return enumValue(value, Set.of("openai", "openai-compatible", "deepseek", "anthropic", "ollama", "local", "custom", "test"), "custom"); }
    private static String safeModel(String value) {
        // Closed catalogue: even a plausible model prefix must not carry arbitrary text or credentials in its suffix.
        return enumValue(value, MODELS, "custom");
    }
    private static String failure(String status, String category) {
        if ("SUCCEEDED".equals(status)) return null;
        return enumValue(category, Set.of("model_error", "cancelled", "unknown", "timeout", "routing_error", "retrieval_error", "tool_error", "verification_failed"),
                "FAILED".equals(status) ? "model_error" : "CANCELLED".equals(status) ? "cancelled" : "unknown");
    }
    private static long duration(long value) { return Math.max(0, Math.min(MAX_DURATION, value)); }
    private static Long counter(Long value) { return value == null || value < 0 || value > 1_000_000_000_000L ? null : value; }
    private static Double scalar(Double value) { return value == null || !Double.isFinite(value) || value < 0 || value > MAX_DURATION ? null : value; }
    private static void put(Map<String,Object> map, String key, Object value) { if (value != null) map.put(key, value); }
}
