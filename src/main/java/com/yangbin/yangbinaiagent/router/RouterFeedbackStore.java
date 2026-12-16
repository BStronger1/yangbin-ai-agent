package com.yangbin.yangbinaiagent.router;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Clock;
import java.util.*;

/** Single-instance, owner-scoped, content-free bounded feedback journal. */
@Service
public class RouterFeedbackStore {
    public record FeedbackEntry(String id, String requestId, String traceId, String originalTier,
            String requestedTier, String intent, String budgetMode, String reason, long createdAt) {
        public FeedbackEntry {
            if (id == null || !id.matches("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}") || createdAt < 0)
                throw new IllegalArgumentException("Invalid feedback identity");
            validate(requestId, traceId, originalTier, requestedTier, intent, budgetMode, reason);
        }
    }
    private static final Set<String> TIERS = Set.of("local", "flash", "pro", "abstain", "mm_ocr_text", "mm_local_vlm", "mm_cloud_vlm");
    private static final Set<String> INTENTS = Set.of("coding_debug_repair", "general_chat_qa", "knowledge_rag_query",
            "local_file_workspace_op", "memory_manage_recall", "out_of_scope_or_unsafe", "task_plan_clarify",
            "tool_mcp_a2a_orchestration", "writing_blog_edit", "unknown", "ocr_text_screenshot", "single_chart_ui",
            "multi_image_complex", "visual_code_debug");
    private static final int MAX_ENTRIES = 500, MAX_FILE_BYTES = 512_000;
    private final ObjectMapper json;
    private final Path root;
    private final Clock clock;
    @Autowired
    public RouterFeedbackStore(ObjectMapper json, @Value("${app.governance.dir:tmp/governance}") String root) {
        this(json, Path.of(root), Clock.systemUTC());
    }
    public RouterFeedbackStore(ObjectMapper json, Path root, Clock clock) {
        this.json = json.copy(); this.root = root.toAbsolutePath().normalize(); this.clock = clock;
        checkPath(this.root);
    }
    private static void validate(String requestId, String traceId, String original, String requested,
            String intent, String budget, String reason) {
        if (requestId != null && !requestId.matches("[a-f0-9]{32}")) throw new IllegalArgumentException("Invalid request ID");
        if (traceId != null && !traceId.matches("(?:[a-f0-9]{32}|[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12})"))
            throw new IllegalArgumentException("Invalid trace ID");
        if (!TIERS.contains(Objects.toString(original, "")) || !TIERS.contains(Objects.toString(requested, ""))
                || !INTENTS.contains(Objects.toString(intent, ""))
                || !Set.of("economy", "balanced", "quality").contains(Objects.toString(budget, ""))
                || !Set.of("user_escalate_retry", "quality_low", "wrong_tier", "other").contains(Objects.toString(reason, "")))
            throw new IllegalArgumentException("Invalid feedback category");
    }
    public synchronized FeedbackEntry record(String owner, String requestId, String traceId, String originalTier,
            String requestedTier, String intent, String budgetMode, String reason) {
        var entry = new FeedbackEntry(UUID.randomUUID().toString(), requestId, traceId, originalTier,
                requestedTier, intent, budgetMode, reason, clock.millis());
        Path file = file(owner);
        var entries = new ArrayList<>(read(file));
        entries.add(entry);
        if (entries.size() > MAX_ENTRIES) entries.removeFirst();
        Path temp = null;
        try {
            checkPath(file); Files.createDirectories(file.getParent()); checkPath(file);
            temp = Files.createTempFile(file.getParent(), ".feedback-", ".tmp");
            try (var writer = Files.newBufferedWriter(temp, StandardCharsets.UTF_8, LinkOption.NOFOLLOW_LINKS)) {
                for (var item : entries) { writer.write(json.writeValueAsString(item)); writer.newLine(); }
            }
            checkPath(file);
            // Fail closed on filesystems without atomic replacement; never publish a partial journal.
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            return entry;
        } catch (Exception failure) { throw new IllegalStateException("Router feedback unavailable"); }
        finally { if (temp != null) try { Files.deleteIfExists(temp); } catch (Exception ignored) {} }
    }
    public synchronized List<FeedbackEntry> recent(String owner) {
        var entries = new ArrayList<>(read(file(owner))); Collections.reverse(entries); return List.copyOf(entries);
    }
    /** Stable, validated snapshot for the content-free offline flywheel export. */
    public synchronized List<FeedbackEntry> flywheelEntries(String owner) {
        return read(file(owner)).stream().sorted(Comparator.comparingLong(FeedbackEntry::createdAt)
                .thenComparing(FeedbackEntry::id)).toList();
    }
    public synchronized Map<String,Object> summary(String owner) {
        var entries = read(file(owner)); var tiers = new TreeMap<String,Long>();
        for (var item : entries) tiers.merge(item.originalTier(), 1L, Long::sum);
        return Map.of("escalationFeedbackCount", entries.size(), "escalationByTier", Map.copyOf(tiers));
    }
    private Path file(String owner) {
        if (!UserContext.validId(owner)) throw new IllegalArgumentException("Invalid feedback owner");
        Path file = root.resolve(owner).resolve("router-feedback.jsonl"); checkPath(file); return file;
    }
    private List<FeedbackEntry> read(Path file) {
        try {
            checkPath(file);
            if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return List.of();
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IllegalStateException();
            byte[] bytes;
            try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) { bytes = input.readNBytes(MAX_FILE_BYTES + 1); }
            if (bytes.length > MAX_FILE_BYTES) throw new IllegalStateException();
            var result = new ArrayList<FeedbackEntry>();
            for (String line : new String(bytes, StandardCharsets.UTF_8).lines().toList()) {
                if (line.isBlank() || result.size() == MAX_ENTRIES) throw new IllegalStateException();
                result.add(json.readerFor(FeedbackEntry.class)
                        .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                        .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(line));
            }
            return result;
        } catch (Exception failure) { throw new IllegalStateException("Router feedback unavailable"); }
    }
    private static void checkPath(Path path) {
        for (Path part = path; part != null; part = part.getParent()) {
            if (Files.isSymbolicLink(part)) throw new IllegalStateException("Router feedback symlink rejected");
            try {
                if (Files.exists(part, LinkOption.NOFOLLOW_LINKS)
                        && Files.readAttributes(part, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isOther())
                    throw new IllegalStateException("Router feedback special path rejected");
            } catch (java.io.IOException e) { throw new IllegalStateException("Router feedback unavailable"); }
        }
    }
}
