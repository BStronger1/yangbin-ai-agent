package com.yangbin.yangbinaiagent.artifacts;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.artifacts.ArtifactSanitizer.DiffLine;
import com.yangbin.yangbinaiagent.artifacts.ArtifactSanitizer.Kind;
import com.yangbin.yangbinaiagent.runtime.AgentEventBus;
import com.yangbin.yangbinaiagent.runtime.AgentRuntimeEvent;
import com.yangbin.yangbinaiagent.security.UserContext;
import com.yangbin.yangbinaiagent.storage.AccountStorageRegistry;
import com.yangbin.yangbinaiagent.storage.WalSegmentedStore;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** Account-isolated interactive Artifacts Canvas store backed by CRC32 segmented WAL. */
@Service
public class ArtifactService {
    public static final int MAX_REVISIONS = 32;
    private static final ObjectMapper JSON = new ObjectMapper();

    public record ArtifactRevision(int revision, String content, String sha256, String summary, long createdAtMs) {}

    public record ArtifactRecord(String artifactId, String conversationId, Kind kind, String title,
                                 long createdAtMs, long updatedAtMs, int currentRevision,
                                 List<ArtifactRevision> revisions) {
        public ArtifactRevision latest() {
            return revisions.get(revisions.size() - 1);
        }
    }

    public record DiffReport(String artifactId, int fromRevision, int toRevision,
                             int added, int removed, List<DiffLine> lines) {}

    private final AccountStorageRegistry.Namespace<ArtifactRecord> store;
    private final AgentEventBus events;

    public ArtifactService(AccountStorageRegistry registry, AgentEventBus events) {
        this.events = events;
        this.store = registry.register("artifacts-canvas", new WalSegmentedStore.Codec<>() {
            @Override
            public String encode(String owner, ArtifactRecord value) throws IOException {
                return JSON.writeValueAsString(new Envelope(owner, value));
            }

            @Override
            public ArtifactRecord decode(String owner, String json) throws IOException {
                var node = JSON.readTree(json);
                if (!owner.equals(node.path("owner").textValue())) throw new IOException("Foreign artifact frame");
                return JSON.treeToValue(node.required("value"), ArtifactRecord.class);
            }

            @Override
            public String key(ArtifactRecord value) { return value.artifactId(); }

            @Override
            public long timestampMs(ArtifactRecord value) { return value.updatedAtMs(); }
        }, 256);
    }

    private record Envelope(String owner, ArtifactRecord value) {}

    public ArtifactRecord create(String conversationId, Kind kind, String title, String content, String summary) {
        String owner = UserContext.current().id();
        String safeTitle = ArtifactSanitizer.cleanTitle(title);
        String validContent = ArtifactSanitizer.validateContent(kind, content);
        long now = System.currentTimeMillis();
        String id = UUID.randomUUID().toString();
        String cleanConv = (conversationId == null || conversationId.isBlank()) ? "standalone" : conversationId.trim();
        if (cleanConv.length() > 100) throw new IllegalArgumentException("Invalid conversationId");
        var rev = new ArtifactRevision(1, validContent, sha256(validContent),
                summary == null || summary.isBlank() ? "初始版本" : summary.trim(), now);
        var record = new ArtifactRecord(id, cleanConv, kind, safeTitle, now, now, 1, List.of(rev));
        store.open(owner).append(record);
        emitTelemetry(owner, id, 1);
        return record;
    }

    public List<ArtifactRecord> list(String conversationId) {
        String owner = UserContext.current().id();
        List<ArtifactRecord> all = store.open(owner).records().reversed();
        if (conversationId == null || conversationId.isBlank()) return all;
        return all.stream().filter(r -> conversationId.equals(r.conversationId())).toList();
    }

    public ArtifactRecord get(String artifactId) {
        String owner = UserContext.current().id();
        if (artifactId == null || artifactId.isBlank()) throw new IllegalArgumentException("Artifact ID required");
        return store.open(owner).get(artifactId).orElseThrow(NoSuchElementException::new);
    }

    public ArtifactRecord addRevision(String artifactId, String content, String summary) {
        String owner = UserContext.current().id();
        ArtifactRecord existing = get(artifactId);
        String valid = ArtifactSanitizer.validateContent(existing.kind(), content);
        return appendRevision(owner, existing, valid, summary == null || summary.isBlank() ? "全量更新" : summary.trim());
    }

    public ArtifactRecord patchRevision(String artifactId, String target, String replacement, String summary) {
        String owner = UserContext.current().id();
        ArtifactRecord existing = get(artifactId);
        String patched = ArtifactSanitizer.applyPatch(existing.latest().content(), target, replacement);
        ArtifactSanitizer.validateContent(existing.kind(), patched);
        return appendRevision(owner, existing, patched, summary == null || summary.isBlank() ? "局部精准修订" : summary.trim());
    }

    public DiffReport diff(String artifactId, Integer fromRevision, Integer toRevision) {
        ArtifactRecord existing = get(artifactId);
        int toRev = toRevision != null ? toRevision : existing.currentRevision();
        int fromRev = fromRevision != null ? fromRevision : Math.max(1, toRev - 1);
        ArtifactRevision from = findRev(existing, fromRev);
        ArtifactRevision to = findRev(existing, toRev);
        List<DiffLine> lines = ArtifactSanitizer.computeLineDiff(from.content(), to.content());
        int added = (int) lines.stream().filter(l -> "+".equals(l.op())).count();
        int removed = (int) lines.stream().filter(l -> "-".equals(l.op())).count();
        return new DiffReport(artifactId, fromRev, toRev, added, removed, lines);
    }

    public String exportDocument(String artifactId) {
        ArtifactRecord record = get(artifactId);
        return ArtifactSanitizer.wrapSandboxHtml(record.kind(), record.title(), record.latest().content());
    }

    private ArtifactRecord appendRevision(String owner, ArtifactRecord existing, String content, String summary) {
        long now = System.currentTimeMillis();
        int nextRev = existing.currentRevision() + 1;
        List<ArtifactRevision> nextList = new ArrayList<>(existing.revisions());
        nextList.add(new ArtifactRevision(nextRev, content, sha256(content), summary, now));
        if (nextList.size() > MAX_REVISIONS) {
            nextList = new ArrayList<>(nextList.subList(nextList.size() - MAX_REVISIONS, nextList.size()));
        }
        ArtifactRecord updated = new ArtifactRecord(existing.artifactId(), existing.conversationId(),
                existing.kind(), existing.title(), existing.createdAtMs(), now, nextRev, List.copyOf(nextList));
        store.open(owner).append(updated);
        emitTelemetry(owner, existing.artifactId(), nextRev);
        return updated;
    }

    private static ArtifactRevision findRev(ArtifactRecord record, int rev) {
        return record.revisions().stream().filter(r -> r.revision() == rev).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Revision not found: " + rev));
    }

    private void emitTelemetry(String owner, String artifactId, int revision) {
        if (events == null) return;
        events.publish(new AgentRuntimeEvent(null, null, artifactId, owner,
                AgentRuntimeEvent.Workspace.CHAT, AgentRuntimeEvent.Stage.EXECUTION,
                AgentRuntimeEvent.EventType.ACTION_END, AgentRuntimeEvent.Status.SUCCEEDED,
                System.currentTimeMillis(), Map.of("count", revision)));
    }

    private static String sha256(String content) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
