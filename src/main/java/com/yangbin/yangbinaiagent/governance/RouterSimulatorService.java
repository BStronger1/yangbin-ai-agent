package com.yangbin.yangbinaiagent.governance;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.util.*;

/** Pure offline arithmetic over owner-scoped snapshots. No router/model client or mutable policy dependency. */
@Service
public class RouterSimulatorService {
    public static final String DISCLAIMER = "基于当前账号留存脱敏轨迹与冻结参考单价的离线预演，非供应商实时账单，不替代真实线上灰度";
    private static final String PRO = "deepseek-v4-pro-0813", FLASH = "deepseek-v4.1-flash-1017", LOCAL = "Qwen/Qwen3-4B";
    private static final List<String> TIERS = List.of("local", "flash", "pro", "mm_ocr_text", "mm_local_vlm", "mm_cloud_vlm", "abstain", "unknown");
    private static final Set<String> LOCAL_TASKS = Set.of("chat", "general_chat_qa", "memory_manage_recall", "local_file_workspace_op");
    private static final Set<String> MM_TASKS = Set.of("ocr_text_screenshot", "single_chart_ui", "multi_image_complex", "visual_code_debug");
    public record Request(String budgetMode, double confidenceThreshold, boolean includeMultimodal, int windowDays) {
        public Request {
            if (!Set.of("economy", "balanced", "quality").contains(Objects.toString(budgetMode, ""))
                    || !Double.isFinite(confidenceThreshold) || confidenceThreshold < 0 || confidenceThreshold > 1
                    || windowDays < 1 || windowDays > 30) throw invalid();
        }
    }
    public record Scenario(String id, int sampleCount, int knownUsageCount, int unknownUsageCount,
                           int knownCostCount, int unknownCostCount, Double estimatedUsd, Double estimatedKnownUsd,
                           Double estimatedSavingsPctVsPro, int comparableSampleCount, Map<String,Integer> tierDistribution,
                           Long estimatedP50LatencyMs, int latencySampleCount, String latencyMethod) {}
    public record Source(int retainedTraceCount, int ledgerEventCount, int ledgerSupplementCount,
                         int excludedByWindowCount, int excludedMultimodalCount, String sampleUnit,
                         String traceScope, String ledgerScope, String deduplication, String pricingVersion,
                         String costMethod, String savingsMethod, String latencyMethod, String policyMethod) {}
    public record Simulation(String schemaVersion, String budgetMode, double confidenceThreshold,
                             boolean includeMultimodal, int windowDays, int sampleCount, int knownUsageCount,
                             int unknownUsageCount, int unknownModelCount, int missingConfidenceCount,
                             int comparableSampleCount, List<Scenario> scenarios, Source source, String disclaimer) {}
    private record Sample(String model, String tier, String task, String status, long startedAt, long duration,
                          Long input, Long output, Double confidence, boolean multimodal) {
        boolean knownUsage() { return !"RUNNING".equals(status) && validTokens(input) && validTokens(output); }
        boolean knownModel() { return ModelGovernance.estimateCostUsd(model, 0L, 0L) != null; }
        boolean comparable() { return knownUsage() && knownModel() && !multimodal && !tier.equals("abstain"); }
    }
    private record Choice(String model, String tier) {}
    private final TaskTraceStore traces;
    private final ModelGovernance governance;
    private final ObjectMapper json;
    private final Clock clock;

    @Autowired
    public RouterSimulatorService(TaskTraceStore traces, ModelGovernance governance, ObjectMapper json) {
        this(traces, governance, json, Clock.systemUTC());
    }
    public RouterSimulatorService(TaskTraceStore traces, ModelGovernance governance, ObjectMapper json, Clock clock) {
        this.traces = Objects.requireNonNull(traces); this.governance = Objects.requireNonNull(governance);
        this.json = json.copy(); this.clock = Objects.requireNonNull(clock);
    }
    /** Strict parser rejects coercion, duplicate fields, trailing values and every external identity selector. */
    public Request parseRequest(String body) {
        if (body == null || body.length() > 4096) throw invalid();
        try {
            JsonNode node = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION).readTree(body);
            if (node == null || !node.isObject()) throw invalid();
            var allowed = Set.of("budgetMode", "confidenceThreshold", "includeMultimodal", "windowDays");
            var fields = node.fieldNames(); while (fields.hasNext()) if (!allowed.contains(fields.next())) throw invalid();
            if (!node.path("budgetMode").isTextual() || !node.path("includeMultimodal").isBoolean()) throw invalid();
            double threshold = .7; int days = 7;
            if (node.has("confidenceThreshold")) {
                if (!node.get("confidenceThreshold").isNumber()) throw invalid();
                threshold = node.get("confidenceThreshold").doubleValue();
            }
            if (node.has("windowDays")) {
                if (!node.get("windowDays").isIntegralNumber() || !node.get("windowDays").canConvertToInt()) throw invalid();
                days = node.get("windowDays").intValue();
            }
            return new Request(node.get("budgetMode").textValue(), threshold, node.get("includeMultimodal").booleanValue(), days);
        } catch (Exception malformed) { throw invalid(); }
    }
    public Simulation simulateCurrent(Request request) {
        String owner = UserContext.current().id(); Objects.requireNonNull(request);
        List<TaskTraceStore.TraceRecord> records = traces.flywheelTraces(owner);
        // events() is deliberately forbidden here: it can settle pending calls and recover/write the ledger.
        List<ModelGovernance.Event> events = governance.readOnlyRecentEventsCurrent();
        List<Sample> all = new ArrayList<>(); Set<String> seen = new HashSet<>();
        for (var t : records) {
            if (!seen.add(t.traceId().toLowerCase(Locale.ROOT))) continue;
            boolean mm = t.routerTier().startsWith("mm_") || MM_TASKS.contains(t.taskType())
                    || t.spans().stream().anyMatch(s -> s.kind().equals("vision") || "multimodal".equals(s.meta().get("modality")));
            Double confidence = t.spans().stream().filter(s -> s.kind().equals("router"))
                    .map(s -> confidence(s.meta().get("confidence"))).filter(Objects::nonNull).findFirst().orElse(null);
            all.add(new Sample(t.model(), observedTier(t.model(), t.routerTier(), mm), t.taskType(), t.status(),
                    t.startedAt(), t.durationMs(), t.inputTokens(), t.outputTokens(), confidence, mm));
        }
        int supplements = 0;
        for (var e : events) {
            if (e == null || !validId(e.traceId()) || !seen.add(e.traceId().toLowerCase(Locale.ROOT))) continue;
            // A ledger event without modality evidence remains unknown; known vision-only models stay multimodal.
            boolean mm = Set.of("Qwen/Qwen2.5-VL-7B-Instruct", "ocr+deepseek-v4.1-flash-1017").contains(Objects.toString(e.model(), ""));
            all.add(new Sample(e.model(), observedTier(e.model(), "unknown", mm), "model_call", e.status(),
                    e.startedAt(), e.durationMs(), e.inputTokens(), e.outputTokens(), null, mm)); supplements++;
        }
        long now = clock.millis(), cutoff = now - Duration.ofDays(request.windowDays()).toMillis();
        var inWindow = all.stream().filter(s -> s.startedAt >= cutoff && s.startedAt <= now).toList();
        var samples = inWindow.stream().filter(s -> request.includeMultimodal() || !s.multimodal).toList();
        int known = (int) samples.stream().filter(Sample::knownUsage).count();
        int comparable = (int) samples.stream().filter(Sample::comparable).count();
        List<Scenario> scenarios = List.of("always_pro", "always_flash", "current_observed", "simulated_policy").stream()
                .map(id -> scenario(id, samples, request, known, comparable)).toList();
        Source source = new Source(records.size(), events.size(), supplements, all.size() - inWindow.size(),
                inWindow.size() - samples.size(), "retained_trace_or_unique_ledger_event; task_only_traces_have_unknown_usage",
                "latest_200_retained_owner_traces_filtered_by_startedAt_rolling_window_inclusive",
                "current_UTC_day_latest_100_events_read_only_snapshot; not_full_window_ledger_history",
                "case_insensitive_traceId; trace_wins; no_requestId_collapse",
                "pricing-v2-verified-20261127_peak_uncached_USD_per_1M_tokens",
                "reuse_observed_input_output_token_counts; no_generated_usage; always_pro_and_always_flash_reprice_all_samples_as_text_token_equivalents_even_multimodal_no_visual_capability_or_complete_vision_billing_claim; output_token_count_may_change_in_reality; estimatedUsd_null_if_any_cost_unknown; estimatedKnownUsd_known_cost_subtotal; local_GPU_cost_excluded",
                "paired_same_samples_only: non_multimodal_non_abstain_completed_known_usage_and_known_observed_price; percentage=(pro-policy)/pro*100; null_if_no_positive_pro_baseline",
                "current_observed_SUCCEEDED_FAILED_CANCELLED_positive_duration_type7_P50; UNKNOWN_or_zero_duration_not_measured; counterfactual_same_owner_window_SUCCEEDED_positive_duration_canonical_actual_model_and_modality_empirical_P50_mapping_then_P50; only_explicit_Qwen_short_name_alias_normalized_not_same_price_or_tier_pooling; null_if_any_target_pool_missing; observed_task_duration_includes_non_model_work; no_causal_speedup_or_SLA_guarantee",
                "offline_rule_v1: simulated_policy_multimodal_and_abstain_preserved; quality_or_missing_confidence_or_confidence_below_threshold=>pro; balanced=>flash; economy=>local_for_local_or_simple_task_else_flash; not_production_router_replay");
        return new Simulation("router-simulator-v1", request.budgetMode(), request.confidenceThreshold(), request.includeMultimodal(),
                request.windowDays(), samples.size(), known, samples.size() - known,
                (int) samples.stream().filter(s -> !s.knownModel()).count(),
                (int) samples.stream().filter(s -> s.confidence == null).count(), comparable, scenarios, source, DISCLAIMER);
    }
    private Scenario scenario(String id, List<Sample> samples, Request request, int known, int comparable) {
        var distribution = new LinkedHashMap<String,Integer>(); TIERS.forEach(t -> distribution.put(t, 0));
        var timingPools = new HashMap<String,List<Long>>();
        for (Sample sample : samples) {
            String key = timingKey(sample.model, sample.multimodal);
            if (key != null && "SUCCEEDED".equals(sample.status) && sample.duration > 0 && sample.duration <= 86_400_000)
                timingPools.computeIfAbsent(key, ignored -> new ArrayList<>()).add(sample.duration);
        }
        List<Long> projected = new ArrayList<>();
        int priced = 0; double cost = 0, pairedCost = 0, pairedPro = 0;
        for (Sample sample : samples) {
            Choice choice = choose(id, sample, request); distribution.merge(choice.tier, 1, Integer::sum);
            if (!id.equals("current_observed")) {
                String key = timingKey(choice.model, sample.multimodal);
                Long timing = key == null ? null : median(timingPools.getOrDefault(key, List.of()));
                if (timing != null) projected.add(timing);
            }
            Double amount = sample.knownUsage() ? ModelGovernance.estimateCostUsd(choice.model, sample.input, sample.output) : null;
            if (amount != null) { priced++; cost += amount; }
            if (sample.comparable()) {
                pairedPro += ModelGovernance.estimateCostUsd(PRO, sample.input, sample.output);
                pairedCost += Objects.requireNonNull(amount);
            }
        }
        List<Long> observed = id.equals("current_observed") ? samples.stream()
                .filter(s -> Set.of("SUCCEEDED", "FAILED", "CANCELLED").contains(Objects.toString(s.status, ""))
                        && s.duration > 0 && s.duration <= 86_400_000)
                .map(Sample::duration).sorted().toList() : List.of();
        Long p50 = id.equals("current_observed") ? median(observed) : projected.size() == samples.size() ? median(projected) : null;
        return new Scenario(id, samples.size(), known, samples.size() - known, priced, samples.size() - priced,
                !samples.isEmpty() && priced == samples.size() ? cost : null, priced > 0 ? cost : null,
                comparable > 0 && pairedPro > 0 ? (pairedPro - pairedCost) / pairedPro * 100 : null, comparable,
                Collections.unmodifiableMap(distribution), p50, id.equals("current_observed") ? observed.size() : projected.size(), id.equals("current_observed")
                ? "observed_explicit_terminal_positive_duration_type7_p50; unknown_and_zero_excluded; not_counterfactual"
                : "empirical_same_model_and_modality_p50_mapping; null_if_any_target_timing_missing; association_not_causal_SLA");
    }
    private Choice choose(String id, Sample sample, Request request) {
        if (id.equals("always_pro")) return new Choice(PRO, "pro");
        if (id.equals("always_flash")) return new Choice(FLASH, "flash");
        if (id.equals("current_observed") || sample.multimodal || sample.tier.equals("abstain")) return new Choice(sample.model, sample.tier);
        if (request.budgetMode().equals("quality") || sample.confidence == null || sample.confidence < request.confidenceThreshold())
            return new Choice(PRO, "pro");
        if (request.budgetMode().equals("economy") && (sample.tier.equals("local") || LOCAL_TASKS.contains(sample.task))) return new Choice(LOCAL, "local");
        return new Choice(FLASH, "flash");
    }
    private static String observedTier(String model, String retained, boolean multimodal) {
        if ("abstain".equals(retained)) return "abstain";
        // Retained router tiers may describe an unapplied shadow suggestion. Actual model is authoritative.
        String actual = Objects.toString(model, "").toLowerCase(Locale.ROOT);
        if (multimodal) return switch (actual) {
            case "ocr+deepseek-v4.1-flash-1017" -> "mm_ocr_text";
            case "qwen/qwen2.5-vl-7b-instruct" -> "mm_local_vlm";
            case "gpt-5.4" -> "mm_cloud_vlm";
            default -> "unknown";
        };
        return switch (actual) {
            case "qwen3-4b", "qwen/qwen3-4b" -> "local";
            case "deepseek-v4.1-flash", "deepseek-v4.1-flash-1017" -> "flash";
            case "deepseek-v4-pro", "deepseek-v4-pro-0813" -> "pro";
            default -> "unknown";
        };
    }
    private static boolean validTokens(Long value) { return value != null && value >= 0 && value <= 1_000_000_000_000L; }
    private static String timingKey(String model, boolean multimodal) {
        if (model == null) return null;
        String actual = model.toLowerCase(Locale.ROOT);
        // A floating provider alias and a dated version can share a price without sharing timing evidence.
        String key = ModelGovernance.estimateCostUsd(model, 0L, 0L) != null
                || Set.of("qwen/qwen2.5-vl-7b-instruct", "ocr+deepseek-v4.1-flash-1017", "gpt-5.4").contains(actual) ? actual : null;
        if ("qwen3-4b".equals(key)) key = "qwen/qwen3-4b";
        return key == null ? null : key + (multimodal ? ":multimodal" : ":text");
    }
    private static Long median(List<Long> values) {
        if (values.isEmpty()) return null;
        var ordered = values.stream().sorted().toList();
        return Math.round(ordered.get((ordered.size() - 1) / 2) / 2.0 + ordered.get(ordered.size() / 2) / 2.0);
    }
    private static Double confidence(Object value) { return value instanceof Number n && Double.isFinite(n.doubleValue()) && n.doubleValue() >= 0 && n.doubleValue() <= 1 ? n.doubleValue() : null; }
    private static boolean validId(String value) { return value != null && value.matches("(?i)([a-f0-9]{32}|[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12})"); }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("Invalid router simulation input"); }
}
