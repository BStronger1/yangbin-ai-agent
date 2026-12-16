package com.yangbin.yangbinaiagent.inference;

import com.yangbin.yangbinaiagent.security.UserContext;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/** Only the returned, request-local Plan contains text. The tracker is not a response or KV cache. */
@Component
public final class PromptPrefixPlanner {
    public record Stable(String system, Map<String, String> toolSchemas, String frozenSkills, String memorySummary) {
        public Stable { toolSchemas = Map.copyOf(toolSchemas); }
        @Override public String toString() { return "Stable[redacted]"; }
    }
    public record Volatile(String timestamp, String session, String recentTurns, String user, String retrieval) {
        @Override public String toString() { return "Volatile[redacted]"; }
    }
    public record Plan(String stablePrefix, String volatileSuffix, String prefixHash, long estimatedPrefixTokens,
                       boolean prefixHit, long estimatedCachedTokens, long estimatedSavedInputTokens,
                       double hitRate, long prefixChurnCount) {
        @Override public String toString() { return "Plan[redacted]"; }
    }
    public record Stats(int retained, long requests, long hits, double hitRate, long prefixChurnCount,
                        long estimatedCachedTokens, long estimatedSavedInputTokens) {}
    private record Key(String modelHash, String prefixHash) {}
    private static final class Tracker {
        final LinkedHashMap<Key, Long> seen = new LinkedHashMap<>(64, .75f, true);
        long requests, hits, churn, reused;
        double rate() { return requests == 0 ? 0 : (double) hits / requests; }
    }
    private final Map<String, Tracker> accounts = new ConcurrentHashMap<>();
    private final Clock clock;
    private final int capacity;
    private final long ttlMs;

    public PromptPrefixPlanner() { this(Clock.systemUTC(), 64, Duration.ofMinutes(5)); }
    public PromptPrefixPlanner(Clock clock, int capacity, Duration ttl) {
        this.clock = Objects.requireNonNull(clock);
        this.capacity = capacity;
        this.ttlMs = ttl.toMillis();
        if (capacity < 1 || ttlMs < 1) throw new IllegalArgumentException("Invalid prefix limits");
    }

    public Plan plan(String owner, String model, Stable stable, Volatile tail) {
        if (!UserContext.validId(owner) || model == null || model.isBlank()) throw new IllegalArgumentException("Invalid scope");
        var prefix = new StringBuilder(Objects.requireNonNull(stable.system()));
        new TreeMap<>(stable.toolSchemas()).forEach((name, schema) -> {
            if (!TOOL.matcher(name).matches()) throw new IllegalArgumentException("Invalid tool name");
            append(prefix, "tool:" + name, Objects.requireNonNull(schema));
        });
        append(prefix, "skills", stable.frozenSkills());
        append(prefix, "memory", stable.memorySummary());
        String text = prefix.toString();
        if (text.isBlank() || TIME.matcher(text).find() || UUID.matcher(text).find())
            throw new IllegalArgumentException("Expected stable instructions; move time and request IDs to suffix");
        var suffix = new StringBuilder();
        append(suffix, "time", tail.timestamp());
        append(suffix, "session", tail.session());
        append(suffix, "history", tail.recentTurns());
        append(suffix, "user", tail.user());
        append(suffix, "retrieval", tail.retrieval());
        var key = new Key(hash(model), hash(text));
        long tokens = (text.getBytes(StandardCharsets.UTF_8).length + 3L) / 4;
        var tracker = accounts.computeIfAbsent(owner, ignored -> new Tracker());
        synchronized (tracker) {
            long now = expire(tracker);
            // Access order also gives the last prefix per model without an unbounded model index.
            for (Key previous : tracker.seen.reversed().keySet()) {
                if (previous.modelHash.equals(key.modelHash)) {
                    if (!previous.equals(key)) tracker.churn++;
                    break;
                }
            }
            boolean hit = tracker.seen.put(key, now) != null;
            if (tracker.seen.size() > capacity) tracker.seen.pollFirstEntry();
            tracker.requests++;
            long reused = hit ? tokens : 0;
            if (hit) tracker.hits++;
            tracker.reused += reused;
            return new Plan(text, suffix.toString(), key.prefixHash, tokens, hit, reused, reused,
                    tracker.rate(), tracker.churn);
        }
    }

    private static void append(StringBuilder out, String label, String value) {
        if (value == null || value.isEmpty()) return;
        if (!out.isEmpty()) out.append('\n');
        out.append('[').append(label).append("]\n").append(value);
    }
    private long expire(Tracker tracker) {
        long now = clock.millis();
        tracker.seen.values().removeIf(at -> at > now || now - at >= ttlMs);
        return now;
    }
    public Stats stats(String owner) {
        if (!UserContext.validId(owner)) throw new IllegalArgumentException("Invalid scope");
        Tracker tracker = accounts.get(owner);
        if (tracker == null) return new Stats(0, 0, 0, 0, 0, 0, 0);
        synchronized (tracker) {
            expire(tracker);
            return new Stats(tracker.seen.size(), tracker.requests, tracker.hits, tracker.rate(),
                    tracker.churn, tracker.reused, tracker.reused);
        }
    }
    static String hash(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    private static final Pattern TOOL = Pattern.compile("[a-zA-Z0-9_.:-]+");
    private static final Pattern TIME = Pattern.compile("\\d{4}-\\d{2}-\\d{2}[Tt ]\\d{2}:\\d{2}:\\d{2}");
    private static final Pattern UUID = Pattern.compile("(?i)(?<![0-9a-f])(?:[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}|[0-9a-f]{32})(?![0-9a-f])");
    private static final Pattern JSON = Pattern.compile("[{}]|\"((?:[^\"\\\\]++|\\\\.)*+)\"(\\s*:)?");

    /** Heuristic only: track sibling keys, not the relative order of keys in different objects. */
    public List<String> diagnosePrefixStability(String rawSystemPrompt) {
        var result = new ArrayList<String>();
        if (TIME.matcher(rawSystemPrompt).find()) result.add("ISO_TIMESTAMP: 将时间戳移到动态后缀");
        if (UUID.matcher(rawSystemPrompt).find()) result.add("UUID: 将请求标识移到会话元信息");
        var keys = new ArrayDeque<String>();
        var matcher = JSON.matcher(rawSystemPrompt);
        while (matcher.find()) {
            if (matcher.group().equals("{")) keys.push("");
            else if (!keys.isEmpty() && matcher.group().equals("}")) keys.pop();
            else if (!keys.isEmpty() && matcher.group(2) != null) {
                if (keys.pop().compareTo(matcher.group(1)) > 0) {
                    result.add("JSON_KEY_ORDER: 按字典序递归序列化 JSON 对象键，保留数组顺序");
                    break;
                }
                keys.push(matcher.group(1));
            }
        }
        return List.copyOf(result);
    }
}
