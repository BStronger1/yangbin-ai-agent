package com.yangbin.yangbinaiagent.coding;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.*;
import com.yangbin.yangbinaiagent.governance.ModelGovernance;
import com.yangbin.yangbinaiagent.governance.TaskTraceStore;
import com.yangbin.yangbinaiagent.runtime.AgentEventBus;
import com.yangbin.yangbinaiagent.runtime.AgentRuntimeEvent;
import com.yangbin.yangbinaiagent.security.UserContext;
import com.yangbin.yangbinaiagent.storage.AccountStorageRegistry;
import com.yangbin.yangbinaiagent.storage.WalSegmentedStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Offline evidence only. Never takes an owner from JSON or handles an executable, command or destination path. */
@Service
public class CodingBestOfKService {
    public record Budget(Long requests, Long tokens, BigDecimal usd) {}
    public record Comparison(String id, PatchVerifierScore verifierScore) {}
    public record Result(String traceId, String projectId, long timestampMs, String verifierVersion, int k,
                         String winnerId, boolean recommended, boolean advisoryOnly, List<Comparison> candidates,
                         Budget budgetUsed, boolean budgetExhausted, boolean cancelled, List<String> selectionRationale,
                         Map<String,List<String>> rejectedReasons, List<String> warnings) {}
    private record Entry(String ownerId, Result result) {}
    private static final Set<String> STATUSES = Set.of("SUCCEEDED", "COMPLETED", "FAILED", "ERROR", "CANCELLED", "INTERRUPTED", "UNKNOWN", "PARTIAL");
    private static final Set<String> STOP_CODES = Set.of("BUDGET_EXHAUSTED", "UNRESERVED_USAGE", "TOTAL_TIMEOUT", "CANCELLED", "ARM_TIMEOUT", "ARM_ERROR");
    private final CodingService coding;
    private final ModelGovernance governance;
    private final AgentEventBus events;
    private final TaskTraceStore traces;
    private final ObjectMapper json;
    private final AccountStorageRegistry.Namespace<Entry> history;
    private final boolean enabled;
    private final int maxK;

    public CodingBestOfKService(CodingService coding, ModelGovernance governance, AgentEventBus events,
                                TaskTraceStore traces, ObjectMapper json, AccountStorageRegistry registry,
                                @Value("${app.coding.best-of-k-enabled:false}") boolean enabled,
                                @Value("${app.coding.best-of-k-max-k:3}") int maxK) {
        this.coding = coding;
        this.governance = governance;
        this.events = events;
        this.traces = traces;
        this.json = json;
        this.enabled = enabled;
        if (maxK < 1 || maxK > 3) throw new IllegalArgumentException("Invalid best-of-k-max-k");
        this.maxK = maxK;
        this.history = registry.register("coding-bok", new HistoryCodec(json), 200);
    }

    private String authorize(String projectId) throws IOException {
        String owner;
        try { owner = UserContext.current().id(); }
        catch (IllegalStateException missing) { throw new ResponseStatusException(HttpStatus.UNAUTHORIZED); }
        if (!enabled) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        coding.requireOwnedProject(projectId);
        return owner;
    }

    public List<Result> history(String projectId) throws IOException {
        String owner = authorize(projectId);
        return history.open(owner).query(projectId, Set.of(), 0, 20).stream().map(Entry::result).toList();
    }

    public Result rank(String projectId, JsonNode input) throws IOException {
        String owner = authorize(projectId);
        long start = System.nanoTime();
        require(input != null && input.isObject());
        JsonNode rows = input.path("candidates");
        boolean cancelled = flag(input, "cancelled"), exhausted = flag(input, "budgetExhausted");
        require(rows.isArray() && !rows.isEmpty() && rows.size() <= maxK);
        int k = input.has("k") ? (int) count(input.get("k"), maxK) : rows.size();
        require(k == rows.size() || k > rows.size() && (exhausted || cancelled));
        var evidence = validateEvidence(rows);
        var usage = budget(input, rows);
        // Validate every dimension, even after a previous dimension hits its ceiling.
        exhausted |= atLimit(input, "maxTotalRequests", usage.requests());
        exhausted |= atLimit(input, "maxTotalTokens", usage.tokens());
        exhausted |= atLimit(input, "maxTotalUsd", usage.usd());
        var comparisons = new ArrayList<Comparison>();
        var rejected = new LinkedHashMap<String,List<String>>();
        var warnings = new ArrayList<String>();
        warnings.add("仅按提交的证据离线排序，未执行代码或复测，不会自动应用补丁；请人工审查。");
        if (usage.requests() == null || usage.tokens() == null || usage.usd() == null)
            warnings.add("部分预算用量未知；已知值仅用于额度预检，非实际账单。");
        if (exhausted || cancelled) warnings.add("预算已用尽或任务已取消，仅比较已提交的候选。");
        Comparison winner = null;
        for (var row : PatchVerifierScore.rankCandidates(evidence)) {
            var score = (PatchVerifierScore) row.get("verifierScore");
            var comparison = new Comparison((String) row.get("id"), score);
            comparisons.add(comparison);
            if (winner == null && score.recommended()) winner = comparison;
            else {
                var reasons = new ArrayList<String>();
                if (row.get("reasonCode") instanceof String code && STOP_CODES.contains(code)) reasons.add(code);
                reasons.addAll(score.warnings());
                reasons.add(score.recommended() ? "LOWER_RANK_OR_TIE" : "NOT_RECOMMENDED");
                rejected.put(comparison.id(), List.copyOf(reasons));
            }
        }
        String traceId = UUID.randomUUID().toString();
        var result = new Result(traceId, projectId, System.currentTimeMillis(), PatchVerifierScore.VERSION, k,
                winner == null ? null : winner.id(), winner != null, true, List.copyOf(comparisons), usage, exhausted,
                cancelled, winner == null ? List.of("NO_ELIGIBLE_CANDIDATE") : winner.verifierScore().signals(),
                Map.copyOf(rejected), List.copyOf(warnings));
        history.open(owner).append(new Entry(owner, result));
        long duration = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        events.publish(new AgentRuntimeEvent(null, traceId, traceId, owner, AgentRuntimeEvent.Workspace.CODING,
                AgentRuntimeEvent.Stage.EXECUTION, AgentRuntimeEvent.EventType.BEST_OF_K_RANKED,
                AgentRuntimeEvent.Status.SUCCEEDED, result.timestampMs(), Map.of("count", rows.size(),
                "durationMs", duration, "passed", result.recommended(), "applied", false)));
        traces.recordSpan(owner, traceId, "verify", "best_of_k", "SUCCEEDED", duration,
                Map.of("count", rows.size(), "passedCount", comparisons.stream().filter(r -> r.verifierScore().recommended()).count()));
        traces.completeTaskTrace(owner, traceId, "SUCCEEDED");
        return result;
    }

    private List<Map<String,Object>> validateEvidence(JsonNode rows) {
        var ids = new HashSet<String>();
        var evidence = new ArrayList<Map<String,Object>>();
        for (JsonNode row : rows) {
            String id = row.path("id").textValue();
            require(id != null && id.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}") && ids.add(id));
            require(row.path("diff").isTextual() && row.get("diff").textValue().length() <= 2_000_000);
            require(!row.has("status") || STATUSES.contains(row.path("status").asText("").toUpperCase(Locale.ROOT)));
            flag(row, "snapshotUnavailable");
            flag(row, "recoveryRequired");
            require(!row.has("receipts") || row.get("receipts").isArray() && row.get("receipts").size() <= 512);
            JsonNode v = row.hasNonNull("verification") ? row.path("verification") : row.path("repairVerification");
            require(v.isMissingNode() || v.isNull() || v.isObject());
            JsonNode checks = v.hasNonNull("obligations") ? v.path("obligations") : v.path("targets");
            require(checks.isMissingNode() || checks.isNull() || checks.isArray() && checks.size() <= 128);
            checkVerification(v);
            for (JsonNode check : checks) {
                require(check.isObject());
                checkVerification(check);
            }
            evidence.add(json.convertValue(row, new TypeReference<Map<String,Object>>() {}));
        }
        return evidence;
    }

    private static void require(boolean valid) {
        if (!valid) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "无效的候选组、证据或预算");
    }
    private static boolean flag(JsonNode node, String key) {
        require(!node.has(key) || node.get(key).isBoolean());
        return node.path(key).asBoolean(false);
    }
    private static void checkVerification(JsonNode v) {
        for (String key : List.of("testsRun", "failures", "errors", "assertionFailures", "executionFailures"))
            if (v.hasNonNull(key)) count(v.get(key), 1_000_000);
    }
    private static long count(JsonNode node, long max) {
        require(node.isIntegralNumber() && node.canConvertToLong() && node.longValue() >= 0 && node.longValue() <= max);
        return node.longValue();
    }
    private static BigDecimal amount(JsonNode node, boolean dollars) {
        if (!dollars) return BigDecimal.valueOf(count(node, 1_000_000_000));
        require(node.isNumber());
        BigDecimal value = node.decimalValue();
        require(value.signum() >= 0 && value.scale() <= 6 && value.compareTo(BigDecimal.valueOf(1_000_000_000)) <= 0);
        return value;
    }
    private static boolean atLimit(JsonNode input, String key, Number used) {
        if (!input.has(key)) return false;
        require(used != null);
        BigDecimal cap = amount(input.get(key), key.equals("maxTotalUsd"));
        int cmp = new BigDecimal(used.toString()).compareTo(cap);
        if (cmp > 0) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "候选组超过总预算");
        return cmp == 0 && (cap.signum() > 0 || !key.equals("maxTotalUsd"));
    }

    // A supplied group total may account for missing telemetry, never contradict known rows.
    private record Meter(BigDecimal known, boolean complete) {
        Long total() { return complete ? known.longValueExact() : null; }
    }
    private static Meter sum(JsonNode rows, JsonNode group, String key, String field) {
        boolean dollars = key.equals("usd"), complete = true;
        BigDecimal known = BigDecimal.ZERO;
        for (var row : rows) {
            var t = row.hasNonNull("telemetry") ? row.path("telemetry") : row.path("exec_telemetry");
            require(t.isMissingNode() || t.isNull() || t.isObject());
            var value = t.path(field);
            if (key.equals("requests") && value.isMissingNode()) value = t.path("actual_requests");
            if (value.isMissingNode() || value.isNull()) complete = false;
            else known = known.add(amount(value, dollars));
        }
        if (group.hasNonNull(key)) {
            var declared = amount(group.get(key), dollars);
            require(declared.compareTo(known) == 0 || !complete && declared.compareTo(known) > 0);
            return new Meter(declared, true);
        }
        return new Meter(known, complete);
    }
    private Budget budget(JsonNode input, JsonNode rows) {
        var group = input.path("budgetUsed");
        require(group.isMissingNode() || group.isObject());
        Meter requests = sum(rows, group, "requests", "requestCount");
        Meter tokens = sum(rows, group, "tokens", "totalTokens");
        Meter usd = sum(rows, group, "usd", "costUsd");
        try {
            governance.checkOfflineBudget(requests.known.longValueExact(), tokens.known.longValueExact(), usd.complete ? usd.known : null);
        } catch (ModelGovernance.Denied denied) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "候选组未通过账号预算预检");
        }
        return new Budget(requests.total(), tokens.total(), usd.complete ? usd.known : null);
    }

    private static final class HistoryCodec implements WalSegmentedStore.Codec<Entry> {
        private final ObjectWriter writer;
        private final ObjectReader reader;
        HistoryCodec(ObjectMapper json) {
            writer = json.writer().without(SerializationFeature.INDENT_OUTPUT).with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
            reader = json.readerFor(Entry.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        }
        private static Entry checked(String owner, Entry entry) throws IOException {
            if (entry == null || !owner.equals(entry.ownerId()) || entry.result() == null
                    || !AgentRuntimeEvent.validCorrelationId(entry.result().traceId())
                    || !AgentRuntimeEvent.validCorrelationId(entry.result().projectId())) throw new IOException("Invalid comparison");
            return entry;
        }
        public String encode(String owner, Entry value) throws IOException { return writer.writeValueAsString(checked(owner, value)); }
        public Entry decode(String owner, String value) throws IOException { return checked(owner, reader.readValue(value)); }
        public String key(Entry value) { return value.result().traceId(); }
        public String category(Entry value) { return value.result().projectId(); }
        public long timestampMs(Entry value) { return value.result().timestampMs(); }
    }
}
