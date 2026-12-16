package com.yangbin.yangbinaiagent.governance;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.yangbin.yangbinaiagent.router.RouterFeedbackStore;
import com.yangbin.yangbinaiagent.router.RouterFeedbackStore.FeedbackEntry;
import com.yangbin.yangbinaiagent.router.SmartRouterClient;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.*;

/** Closed, content-free flywheel-v1 projection. No prompts, spans, owners or provider metadata leave it. */
@Service
public class FlywheelExportService {
    private static final List<String> TEXT_TIERS = List.of("local", "flash", "pro");
    private static final List<String> MM_TIERS = List.of("mm_ocr_text", "mm_local_vlm", "mm_cloud_vlm");
    private static final Set<String> ABNORMAL = Set.of("FAILED", "CANCELLED", "UNKNOWN");
    private final RouterFeedbackStore feedback;
    private final TaskTraceStore traces;
    private final ObjectMapper json;
    private final Clock clock;

    @Autowired
    public FlywheelExportService(RouterFeedbackStore feedback, TaskTraceStore traces, ObjectMapper json) {
        this(feedback, traces, json, Clock.systemUTC());
    }
    public FlywheelExportService(RouterFeedbackStore feedback, TaskTraceStore traces, ObjectMapper json, Clock clock) {
        this.feedback = feedback; this.traces = traces; this.clock = clock;
        this.json = json.copy().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                .disable(SerializationFeature.INDENT_OUTPUT);
    }

    public Map<String,Object> exportCurrent() { return exportBundle(UserContext.current().id()); }
    public Map<String,Object> statsCurrent() { return snapshot(UserContext.current().id()).stats(); }
    public ObjectNode withStats(Object legacySummary) {
        String owner = UserContext.current().id();
        ObjectNode result = json.valueToTree(legacySummary);
        // Optional journal diagnostics must not take the existing governance ledger offline.
        try { result.set("flywheelStats", json.valueToTree(snapshot(owner).stats())); }
        catch (IllegalStateException unavailable) { result.putNull("flywheelStats"); }
        return result;
    }

    /** Owner is supplied only by authenticated server code, never by an export request parameter. */
    public Map<String,Object> exportBundle(String owner) {
        Snapshot snapshot = snapshot(owner);
        var result = new TreeMap<String,Object>();
        result.put("schemaVersion", "flywheel-v1");
        result.put("exportedAt", clock.instant().toString());
        result.put("redacted", true);
        result.put("feedbackEntries", snapshot.feedback());
        result.put("failedTraces", snapshot.traces());
        result.put("flywheelStats", snapshot.stats());
        result.put("fingerprintSha256", fingerprint(result));
        return Collections.unmodifiableMap(result);
    }

    /** SHA-256 of the entire ASCII JSON payload except this fingerprint, recursively sorted, no whitespace. */
    public String fingerprint(Map<String,?> bundle) {
        var payload = new TreeMap<String,Object>(bundle); payload.remove("fingerprintSha256");
        try { return digest(json.writeValueAsBytes(payload)); }
        catch (Exception invalid) { throw new IllegalStateException("Flywheel fingerprint unavailable"); }
    }

    private record Snapshot(List<Map<String,Object>> feedback, List<Map<String,Object>> traces, Map<String,Object> stats) {}
    private record FeedbackKey(String requestId, String traceId, String originalTier, String requestedTier, String intent) {}
    private record Bucket(String intent, String originalTier) implements Comparable<Bucket> {
        public int compareTo(Bucket other) { int intentOrder = intent.compareTo(other.intent); return intentOrder != 0 ? intentOrder : originalTier.compareTo(other.originalTier); }
    }
    private record Transition(String intent, String originalTier, String requestedTier) implements Comparable<Transition> {
        public int compareTo(Transition other) {
            int first = new Bucket(intent, originalTier).compareTo(new Bucket(other.intent, other.originalTier));
            return first != 0 ? first : requestedTier.compareTo(other.requestedTier);
        }
    }
    private Snapshot snapshot(String owner) {
        if (!UserContext.validId(owner)) throw new IllegalArgumentException("Invalid flywheel owner");
        List<FeedbackEntry> entries = feedback.flywheelEntries(owner);
        var projected = new ArrayList<Map<String,Object>>();
        var unique = new LinkedHashMap<FeedbackKey,FeedbackEntry>();
        for (FeedbackEntry entry : entries) {
            var row = new TreeMap<String,Object>();
            String requestId = pseudonym(owner, "request", entry.requestId());
            if (requestId == null && entry.traceId() == null) requestId = pseudonym(owner, "feedback", entry.id());
            row.put("requestId", requestId); row.put("traceId", pseudonym(owner, "trace", entry.traceId()));
            row.put("recordedAt", entry.createdAt()); row.put("originalTier", entry.originalTier());
            row.put("requestedTier", entry.requestedTier()); row.put("intent", entry.intent()); row.put("budgetMode", entry.budgetMode());
            projected.add(Collections.unmodifiableMap(row));
            unique.putIfAbsent(new FeedbackKey(requestId, (String) row.get("traceId"), entry.originalTier(), entry.requestedTier(), entry.intent()), entry);
        }
        var buckets = new TreeMap<Bucket,int[]>(); var transitions = new TreeMap<Transition,Integer>();
        var intents = new TreeMap<String,Integer>(); var upgrades = new ArrayList<FeedbackEntry>();
        for (FeedbackEntry entry : unique.values()) {
            int[] bucket = buckets.computeIfAbsent(new Bucket(entry.intent(), entry.originalTier()), ignored -> new int[2]);
            bucket[0]++;
            if (!validUpgrade(entry)) continue;
            bucket[1]++; upgrades.add(entry);
            transitions.merge(new Transition(entry.intent(), entry.originalTier(), entry.requestedTier()), 1, Integer::sum);
            intents.merge(entry.intent(), 1, Integer::sum);
        }
        var rates = new ArrayList<Map<String,Object>>();
        buckets.forEach((bucket, counts) -> rates.add(Map.of("intent", bucket.intent(), "originalTier", bucket.originalTier(),
                "feedbackCount", counts[0], "escalationCount", counts[1], "escalationRate", (double) counts[1] / counts[0])));
        var hotspots = transitions.entrySet().stream()
                .sorted(Comparator.<Map.Entry<Transition,Integer>>comparingInt(Map.Entry::getValue).reversed().thenComparing(Map.Entry::getKey))
                .limit(10).map(e -> Map.<String,Object>of("intent", e.getKey().intent(), "originalTier", e.getKey().originalTier(),
                        "requestedTier", e.getKey().requestedTier(), "count", e.getValue())).toList();
        var intentDistribution = intents.entrySet().stream().sorted(Map.Entry.<String,Integer>comparingByValue().reversed().thenComparing(Map.Entry::getKey))
                .map(e -> Map.<String,Object>of("intent", e.getKey(), "count", e.getValue())).toList();
        List<TaskTraceStore.TraceRecord> records = traces.flywheelTraces(owner);
        var traceRows = new ArrayList<Map<String,Object>>(); int failedCount = 0, escalatedCount = 0;
        for (var trace : records) {
            var matched = upgrades.stream().filter(e -> matchesTrace(e, trace)).toList();
            boolean abnormal = ABNORMAL.contains(trace.status());
            if (abnormal) failedCount++;
            if (!matched.isEmpty()) escalatedCount++;
            if (!abnormal && matched.isEmpty()) continue;
            String intent = traceIntent(trace);
            FeedbackEntry last = matched.isEmpty() ? null : matched.getLast();
            var row = new TreeMap<String,Object>();
            row.put("traceId", pseudonym(owner, "trace", trace.traceId()));
            row.put("requestId", pseudonym(owner, "request", trace.requestId()));
            row.put("status", trace.status()); row.put("intent", intent);
            row.put("originalTier", trace.routerTier()); row.put("requestedTier", last == null ? null : last.requestedTier());
            row.put("stepCount", trace.spans().size());
            row.put("failedStepCount", trace.spans().stream().filter(s -> ABNORMAL.contains(s.status())).count());
            row.put("escalationCount", matched.size()); traceRows.add(Collections.unmodifiableMap(row));
        }
        var stats = new TreeMap<String,Object>();
        stats.put("retainedFeedbackCount", entries.size()); stats.put("totalEscalationFeedback", upgrades.size());
        stats.put("duplicateFeedbackCount", entries.size() - unique.size());
        stats.put("invalidTransitionCount", unique.size() - upgrades.size());
        stats.put("failedTraceCount", failedCount); stats.put("escalatedTraceCount", escalatedCount); stats.put("traceCount", records.size());
        // Feedback is voluntary and journals are bounded. These are not request-wide or lifetime escalation rates.
        stats.put("denominator", "retained_feedback_entries"); stats.put("escalationRateByTier", List.copyOf(rates));
        stats.put("escalationHotspots", hotspots); stats.put("intentDistribution", intentDistribution);
        stats.put("retention", Map.of("feedbackLimit", 500, "traceLimit", 200));
        return new Snapshot(List.copyOf(projected), List.copyOf(traceRows), Collections.unmodifiableMap(stats));
    }
    private static boolean matchesTrace(FeedbackEntry entry, TaskTraceStore.TraceRecord trace) {
        // An explicit trace ID wins: shared request IDs must not link one retry to every model call.
        if (entry.traceId() != null) return entry.traceId().equalsIgnoreCase(trace.traceId());
        return entry.requestId() != null && entry.requestId().equalsIgnoreCase(trace.requestId());
    }
    private static String traceIntent(TaskTraceStore.TraceRecord trace) {
        if (SmartRouterClient.INTENTS.contains(trace.taskType()) || SmartRouterClient.MULTIMODAL_INTENTS.contains(trace.taskType())) return trace.taskType();
        return trace.spans().stream().filter(s -> s.kind().equals("router"))
                .map(s -> Objects.toString(s.meta().get("intent"), "unknown"))
                .filter(s -> SmartRouterClient.INTENTS.contains(s) || SmartRouterClient.MULTIMODAL_INTENTS.contains(s)).findFirst().orElse("unknown");
    }
    private static boolean validUpgrade(FeedbackEntry entry) {
        if (entry.intent().equals("out_of_scope_or_unsafe")) return false;
        List<String> tiers = SmartRouterClient.INTENTS.contains(entry.intent()) ? TEXT_TIERS
                : SmartRouterClient.MULTIMODAL_INTENTS.contains(entry.intent()) ? MM_TIERS : List.of();
        int original = tiers.indexOf(entry.originalTier()), requested = tiers.indexOf(entry.requestedTier());
        return original >= 0 && requested > original;
    }
    private static String pseudonym(String owner, String kind, String value) {
        return value == null ? null : digest((owner + ":" + kind + ":" + value.toLowerCase(Locale.ROOT)).getBytes(StandardCharsets.UTF_8));
    }
    private static String digest(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException("SHA-256 unavailable"); }
    }
}
