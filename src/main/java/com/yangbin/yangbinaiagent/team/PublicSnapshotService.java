package com.yangbin.yangbinaiagent.team;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.security.PiiGuardService;
import com.yangbin.yangbinaiagent.security.UserContext;
import com.yangbin.yangbinaiagent.storage.AccountStorageRegistry;
import com.yangbin.yangbinaiagent.storage.WalSegmentedStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.security.SecureRandom;
import java.util.*;

/**
 * Generates & serves PII-redacted, time-bounded, revocable read-only public trace/eval snapshots (/s/:token).
 */
@Service
public class PublicSnapshotService {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final SecureRandom RNG = new SecureRandom();

    public record SnapshotTraceEntry(String step, String stage, long latencyMs, String summary) {}

    public record StoredSnapshot(String token, String creatorId, String title, String summary,
                                 Map<String, Object> metrics, List<SnapshotTraceEntry> traces,
                                 int piiRedactedCount, long createdAtMs, long expiresAtMs, boolean revoked) {
        public StoredSnapshot {
            metrics = metrics == null ? Map.of() : Map.copyOf(metrics);
            traces = traces == null ? List.of() : List.copyOf(traces);
        }
    }

    public record PublicSnapshotView(String token, String title, String summary,
                                     Map<String, Object> metrics, List<SnapshotTraceEntry> traces,
                                     int piiRedactedCount, long createdAtMs, long expiresAtMs, boolean readOnly) {}

    private final AccountStorageRegistry.Namespace<StoredSnapshot> store;

    @Autowired
    public PublicSnapshotService(AccountStorageRegistry registry) {
        this.store = registry.register("public-snapshots", new WalSegmentedStore.Codec<>() {
            @Override
            public String encode(String owner, StoredSnapshot value) throws IOException {
                return JSON.writeValueAsString(new Envelope(owner, value));
            }

            @Override
            public StoredSnapshot decode(String owner, String json) throws IOException {
                var node = JSON.readTree(json);
                if (!owner.equals(node.path("owner").textValue())) throw new IOException("Foreign snapshot frame");
                return JSON.treeToValue(node.required("value"), StoredSnapshot.class);
            }

            @Override
            public String key(StoredSnapshot value) { return value.token(); }

            @Override
            public long timestampMs(StoredSnapshot value) { return value.createdAtMs(); }
        }, 512);
    }

    private record Envelope(String owner, StoredSnapshot value) {}

    public PublicSnapshotView createSnapshot(String title, String summary, Map<String, Object> metrics,
                                             List<SnapshotTraceEntry> traces, long ttlMinutes) {
        String creator = UserContext.current().id();
        long now = System.currentTimeMillis();
        long boundedTtl = Math.max(1, Math.min(43_200, ttlMinutes <= 0 ? 1440 : ttlMinutes));

        PiiGuardService redactor = new PiiGuardService();
        redactor.setMode("redact");
        redactor.setOutboundEnabled(true);

        int[] count = {0};
        String safeTitle = redactString(redactor, Objects.requireNonNullElse(title, "评测只读快照"), count);
        String safeSummary = redactString(redactor, Objects.requireNonNullElse(summary, ""), count);

        List<SnapshotTraceEntry> safeTraces = new ArrayList<>();
        if (traces != null) {
            for (var entry : traces) {
                if (entry == null) continue;
                safeTraces.add(new SnapshotTraceEntry(
                        redactString(redactor, Objects.requireNonNullElse(entry.step(), "step"), count),
                        redactString(redactor, Objects.requireNonNullElse(entry.stage(), "trace"), count),
                        Math.max(0, entry.latencyMs()),
                        redactString(redactor, Objects.requireNonNullElse(entry.summary(), ""), count)
                ));
            }
        }

        Map<String, Object> safeMetrics = new LinkedHashMap<>();
        if (metrics != null) {
            metrics.forEach((k, v) -> {
                if (k != null && v != null) {
                    safeMetrics.put(k, v instanceof String s ? redactString(redactor, s, count) : v);
                }
            });
        }

        String token = generateUrlToken();
        var stored = new StoredSnapshot(
                token, creator, safeTitle, safeSummary, safeMetrics, safeTraces,
                count[0], now, now + boundedTtl * 60_000L, false);
        store.open("admin").append(stored);
        return toPublicView(stored);
    }

    public List<PublicSnapshotView> listMySnapshots() {
        String creator = UserContext.current().id();
        long now = System.currentTimeMillis();
        return store.open("admin").records().stream()
                .filter(s -> s.creatorId().equals(creator) && !s.revoked() && s.expiresAtMs() > now)
                .sorted(Comparator.comparingLong(StoredSnapshot::createdAtMs).reversed())
                .map(PublicSnapshotService::toPublicView)
                .toList();
    }

    public PublicSnapshotView getPublicSnapshot(String token) {
        if (token == null || !token.matches("[A-Za-z0-9_-]{12,64}")) {
            throw new NoSuchElementException("无效快照令牌");
        }
        var snap = store.open("admin").get(token)
                .orElseThrow(() -> new NoSuchElementException("快照不存在"));
        if (snap.revoked() || System.currentTimeMillis() > snap.expiresAtMs()) {
            throw new NoSuchElementException("快照已过期或已被撤销");
        }
        return toPublicView(snap);
    }

    public void revoke(String token) {
        String actor = UserContext.current().id();
        var snap = store.open("admin").get(token)
                .orElseThrow(() -> new NoSuchElementException("快照不存在"));
        if (!snap.creatorId().equals(actor) && !"admin".equals(actor)) {
            throw new TeamSpaceService.AccessDeniedException("仅创建者或管理员可撤销快照");
        }
        var updated = new StoredSnapshot(
                snap.token(), snap.creatorId(), snap.title(), snap.summary(), snap.metrics(), snap.traces(),
                snap.piiRedactedCount(), snap.createdAtMs(), snap.expiresAtMs(), true);
        store.open("admin").append(updated);
    }

    private static String redactString(PiiGuardService redactor, String input, int[] redactedCounter) {
        var res = redactor.inspectOutbound(input);
        redactedCounter[0] += res.redactedCount();
        return res.sanitizedText();
    }

    private static PublicSnapshotView toPublicView(StoredSnapshot s) {
        return new PublicSnapshotView(
                s.token(), s.title(), s.summary(), s.metrics(), s.traces(),
                s.piiRedactedCount(), s.createdAtMs(), s.expiresAtMs(), true);
    }

    private static String generateUrlToken() {
        byte[] bytes = new byte[16];
        RNG.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
