package com.yangbin.yangbinaiagent.governance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/** Deterministic, content-free diagnostics over bounded owner-only operational snapshots. */
@Service
public class GovernanceAnalyticsService {
    public record RouterTierStats(String routerTier, int count, Double successRate, Long p50DurationMs,
                                  Long p95DurationMs, Long p50TtftMs, Double avgRouterDurationMs) {}
    public record TaskTypeStats(String taskType, int count, Double successRate, Long p50DurationMs) {}
    public record FailureStats(String failureCategory, int count) {}
    public record SpanKindStats(String spanKind, int count, int failedCount, Double avgDurationMs,
                                int durationSampleCount, long totalDurationMs) {}
    public record DagSummary(int dagTaskCount, int candidateDagTaskCount, double avgConcurrency,
                             double avgSavedDurationMs, boolean observationalEstimate, String method) {}
    public record Source(int traceCount, int ledgerEventCount, int ledgerSupplementCount,
                         int traceRetentionLimit, int ledgerRecentLimit, String ledgerScope,
                         String deduplication, String successRateDenominator, String latencySamples,
                         String percentileMethod, String spanFailureStatuses) {}
    public record Analytics(int totalSamples, Source source, List<RouterTierStats> byRouterTier,
                            List<TaskTypeStats> byTaskType, List<FailureStats> failureBreakdown,
                            List<SpanKindStats> spanKindStats, DagSummary dagSummary) {}
    private record Sample(String status, String tier, String taskType, String failureCategory,
                          long durationMs, Long ttftMs, Double routerDurationMs) {}
    private record Interval(long start, long end) {}
    private static final List<String> TIERS = List.of("local", "flash", "pro", "mm_ocr_text", "mm_local_vlm", "mm_cloud_vlm", "abstain", "unknown");
    private static final List<String> KINDS = List.of("router", "rag", "memory", "llm", "tool", "verify", "vision", "visual_check", "pii_guard");
    private static final Set<String> STATUSES = Set.of("RUNNING", "SUCCEEDED", "FAILED", "CANCELLED", "UNKNOWN");
    private static final Set<String> ABNORMAL = Set.of("FAILED", "CANCELLED", "UNKNOWN");
    private static final Set<String> DAG_NAMES = Set.of("dag_planner", "dag_researcher", "dag_analyst", "dag_synthesizer", "dag_verifier", "dag_reviser");
    private static final String DAG_METHOD = "observed_dag_node_intervals: concurrency=sum(duration)/union(duration); savedMs=sum(duration)-union(duration); means_over_parallel_tasks; excludes_non_dag_and_idle_gaps; not_counterfactual_speedup";
    private static final long MAX_DURATION = 86_400_000L;
    private final TaskTraceStore traces;
    private final ModelGovernance governance;
    private final ObjectMapper json;

    public GovernanceAnalyticsService(TaskTraceStore traces, ModelGovernance governance, ObjectMapper json) {
        this.traces = Objects.requireNonNull(traces); this.governance = governance;
        this.json = json.copy().disable(SerializationFeature.INDENT_OUTPUT);
    }

    /** Identity is read only from authenticated context; no caller-supplied owner is accepted. */
    public Analytics analyticsCurrent() {
        String owner = UserContext.current().id();
        List<TaskTraceStore.TraceRecord> records = traces.flywheelTraces(owner);
        List<ModelGovernance.Event> events = governance == null ? List.of() : governance.events();
        var samples = new ArrayList<Sample>(); var seen = new HashSet<String>();
        for (var trace : records) {
            seen.add(trace.traceId().toLowerCase(Locale.ROOT));
            samples.add(new Sample(trace.status(), trace.routerTier(), trace.taskType(), trace.failureCategory(),
                    trace.durationMs(), trace.ttftMs(), trace.routerLatencyMs()));
        }
        int supplemented = 0;
        for (var event : events) {
            // Missing/invalid IDs cannot establish a unique observation and never become supplemental calls.
            if (event == null || event.traceId() == null || !event.traceId().matches("(?i)([a-f0-9]{32}|[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12})")
                    || !seen.add(event.traceId().toLowerCase(Locale.ROOT))) continue;
            String status = STATUSES.contains(Objects.toString(event.status(), "")) ? event.status() : "UNKNOWN";
            String failure = switch (status) { case "FAILED" -> "model_error"; case "CANCELLED" -> "cancelled"; case "UNKNOWN" -> "unknown"; default -> null; };
            samples.add(new Sample(status, "unknown", "model_call", failure, boundedDuration(event.durationMs()),
                    measuredLong(event.ttftMs()), measuredDouble(event.routerLatencyMs())));
            supplemented++;
        }
        var tiers = new ArrayList<RouterTierStats>();
        for (String tier : TIERS) {
            var group = samples.stream().filter(s -> s.tier().equals(tier)).toList();
            List<Long> duration = durations(group);
            tiers.add(new RouterTierStats(tier, group.size(), successRate(group), percentile(duration, .50),
                    percentile(duration, .95), percentile(group.stream().filter(s -> !s.status().equals("RUNNING"))
                    .map(Sample::ttftMs).filter(Objects::nonNull).toList(), .50),
                    average(group.stream().map(Sample::routerDurationMs).filter(Objects::nonNull).toList())));
        }
        var taskGroups = new TreeMap<String,List<Sample>>();
        for (Sample sample : samples) taskGroups.computeIfAbsent(sample.taskType(), ignored -> new ArrayList<>()).add(sample);
        List<TaskTypeStats> taskTypes = taskGroups.entrySet().stream().map(e -> new TaskTypeStats(e.getKey(), e.getValue().size(),
                successRate(e.getValue()), percentile(durations(e.getValue()), .50))).toList();
        var failures = new TreeMap<String,Integer>();
        samples.stream().filter(s -> ABNORMAL.contains(s.status())).forEach(s -> failures.merge(
                Objects.toString(s.failureCategory(), "unknown"), 1, Integer::sum));
        List<FailureStats> breakdown = failures.entrySet().stream()
                .sorted(Map.Entry.<String,Integer>comparingByValue().reversed().thenComparing(Map.Entry::getKey))
                .map(e -> new FailureStats(e.getKey(), e.getValue())).toList();
        var spans = new ArrayList<SpanKindStats>();
        for (String kind : KINDS) {
            var group = records.stream().flatMap(t -> t.spans().stream()).filter(s -> s.kind().equals(kind)).toList();
            var completed = group.stream().filter(s -> !s.status().equals("RUNNING")).toList();
            long totalDuration = completed.stream().mapToLong(TaskTraceStore.TraceSpan::durationMs).sum();
            spans.add(new SpanKindStats(kind, group.size(), (int) group.stream().filter(s -> ABNORMAL.contains(s.status())).count(),
                    completed.isEmpty() ? null : (double) totalDuration / completed.size(), completed.size(), totalDuration));
        }
        Source source = new Source(records.size(), events.size(), supplemented, 200, 100, "current_utc_day_recent_events",
                "traceId_case_insensitive_trace_wins", "all_samples_including_running", "duration_and_ttft_non_running; router_all_observed_including_running; missing_measurements_excluded",
                "linear_interpolation_(n-1)*q_rounded_to_ms", "FAILED,CANCELLED,UNKNOWN");
        return new Analytics(samples.size(), source, List.copyOf(tiers), taskTypes, breakdown, List.copyOf(spans), dagSummary(records));
    }

    /** Only aggregate fields are exported: no owner, trace identifiers, model text, prompts or arbitrary metadata. */
    public Map<String,Object> exportCurrent() {
        var result = new TreeMap<String,Object>();
        result.put("schemaVersion", "analytics-v1"); result.put("redacted", true);
        result.put("analytics", analyticsCurrent());
        result.put("fingerprintSpec", "SHA-256 of UTF-8 compact JSON, recursively sorted object keys, excluding fingerprintSha256");
        result.put("fingerprintSha256", fingerprint(result));
        return Collections.unmodifiableMap(result);
    }
    public String exportJsonCurrent() { return canonicalJson(exportCurrent()); }

    /** All cells, including fixed header text, go through the same formula-injection defence. */
    public String exportCsvCurrent() {
        Analytics data = analyticsCurrent(); var out = new StringBuilder();
        csvRow(out, "dimension", "key", "count", "successRate", "p50DurationMs", "p95DurationMs", "p50TtftMs",
                "avgRouterDurationMs", "failedCount", "avgDurationMs", "avgConcurrency", "avgSavedDurationMs", "observationalEstimate",
                "durationSampleCount", "totalDurationMs");
        for (var row : data.byRouterTier()) csvRow(out, "routerTier", row.routerTier(), row.count(), row.successRate(), row.p50DurationMs(),
                row.p95DurationMs(), row.p50TtftMs(), row.avgRouterDurationMs(), null, null, null, null, null);
        for (var row : data.byTaskType()) csvRow(out, "taskType", row.taskType(), row.count(), row.successRate(), row.p50DurationMs(),
                null, null, null, null, null, null, null, null);
        for (var row : data.failureBreakdown()) csvRow(out, "failureCategory", row.failureCategory(), row.count(), null, null,
                null, null, null, null, null, null, null, null);
        for (var row : data.spanKindStats()) csvRow(out, "spanKind", row.spanKind(), row.count(), null, null, null, null, null,
                row.failedCount(), row.avgDurationMs(), null, null, null, row.durationSampleCount(), row.totalDurationMs());
        var dag = data.dagSummary();
        csvRow(out, "dag", "parallel_tasks", dag.dagTaskCount(), null, null, null, null, null, null, null,
                dag.avgConcurrency(), dag.avgSavedDurationMs(), true);
        csvRow(out, "dag", "candidate_tasks", dag.candidateDagTaskCount(), null, null, null, null, null, null, null, null, null, true);
        csvRow(out, "source", "retained_traces_max_200", data.source().traceCount(), null, null, null, null, null, null, null, null, null, null);
        csvRow(out, "source", "current_utc_day_recent_ledger_max_100", data.source().ledgerEventCount(), null, null, null, null, null, null, null, null, null, null);
        csvRow(out, "source", "ledger_supplement_trace_id_deduplicated", data.source().ledgerSupplementCount(), null, null, null, null, null, null, null, null, null, null);
        csvRow(out, "definition", data.source().successRateDenominator(), null, null, null, null, null, null, null, null, null, null, null);
        csvRow(out, "definition", data.source().percentileMethod(), null, null, null, null, null, null, null, null, null, null, null);
        csvRow(out, "definition", DAG_METHOD, null, null, null, null, null, null, null, null, null, null, true);
        return out.toString();
    }
    public static String csvCell(Object value) {
        String cell = value == null ? "" : value.toString();
        // Also inspect after whitespace/control characters, which spreadsheet importers may trim.
        int first = 0;
        while (first < cell.length() && Character.isWhitespace(cell.charAt(first))) first++;
        boolean unsafe = !cell.isEmpty() && "=+-@\t\r\n".indexOf(cell.charAt(0)) >= 0;
        unsafe |= first < cell.length() && "=+-@".indexOf(cell.charAt(first)) >= 0;
        if (unsafe) cell = "'" + cell;
        return "\"" + cell.replace("\"", "\"\"") + "\"";
    }
    private static void csvRow(StringBuilder out, Object... cells) {
        for (int i = 0; i < 15; i++) { if (i > 0) out.append(','); out.append(csvCell(i < cells.length ? cells[i] : null)); }
        out.append("\r\n");
    }
    public String fingerprint(Map<String,?> bundle) {
        var payload = new TreeMap<String,Object>(bundle); payload.remove("fingerprintSha256");
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(canonicalJson(payload).getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException("SHA-256 unavailable"); }
    }
    private String canonicalJson(Object value) {
        try { return json.writeValueAsString(sorted(json.valueToTree(value))); }
        catch (Exception invalid) { throw new IllegalStateException("Analytics serialization unavailable"); }
    }
    private JsonNode sorted(JsonNode node) {
        if (node.isObject()) {
            ObjectNode ordered = json.createObjectNode(); var names = new TreeSet<String>(); node.fieldNames().forEachRemaining(names::add);
            for (String name : names) ordered.set(name, sorted(node.get(name)));
            return ordered;
        }
        if (node.isArray()) { ArrayNode ordered = json.createArrayNode(); node.forEach(child -> ordered.add(sorted(child))); return ordered; }
        return node;
    }
    private static DagSummary dagSummary(List<TaskTraceStore.TraceRecord> records) {
        int candidates = 0, parallel = 0; double concurrency = 0, savings = 0;
        for (var trace : records) {
            var intervals = trace.spans().stream().filter(s -> DAG_NAMES.contains(s.name()) && s.durationMs() > 0)
                    .map(s -> new Interval(s.offsetMs(), s.offsetMs() + s.durationMs()))
                    .sorted(Comparator.comparingLong(Interval::start).thenComparingLong(Interval::end)).toList();
            if (intervals.isEmpty()) continue;
            candidates++;
            long total = 0, union = 0, start = intervals.getFirst().start(), end = start;
            for (Interval interval : intervals) {
                total += interval.end() - interval.start();
                if (interval.start() > end) { union += end - start; start = interval.start(); end = interval.end(); }
                else end = Math.max(end, interval.end());
            }
            union += end - start;
            if (union <= 0 || total <= union) continue;
            parallel++; concurrency += (double) total / union; savings += total - union;
        }
        return new DagSummary(parallel, candidates, parallel == 0 ? 0 : concurrency / parallel,
                parallel == 0 ? 0 : savings / parallel, true, DAG_METHOD);
    }
    /** Same type-7 interpolation and millisecond rounding as ModelGovernance.LatencyProfile. */
    private static Long percentile(List<Long> values, double quantile) {
        if (values.isEmpty()) return null;
        List<Long> sorted = values.stream().sorted().toList(); double index = (sorted.size() - 1) * quantile;
        int low = (int) Math.floor(index), high = (int) Math.ceil(index);
        return Math.round(sorted.get(low) + (sorted.get(high) - sorted.get(low)) * (index - low));
    }
    private static List<Long> durations(List<Sample> samples) {
        return samples.stream().filter(s -> !s.status().equals("RUNNING")).map(Sample::durationMs).toList();
    }
    private static Double successRate(List<Sample> samples) {
        return samples.isEmpty() ? null : (double) samples.stream().filter(s -> s.status().equals("SUCCEEDED")).count() / samples.size();
    }
    private static Double average(List<Double> values) { return values.isEmpty() ? null : values.stream().mapToDouble(Double::doubleValue).average().orElseThrow(); }
    private static long boundedDuration(long value) { return Math.max(0, Math.min(MAX_DURATION, value)); }
    private static Long measuredLong(Long value) { return value == null || value < 0 || value > 1_000_000_000_000L ? null : value; }
    private static Double measuredDouble(Double value) { return value == null || !Double.isFinite(value) || value < 0 || value > MAX_DURATION ? null : value; }
}
