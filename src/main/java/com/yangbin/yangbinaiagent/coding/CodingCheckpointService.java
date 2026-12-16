package com.yangbin.yangbinaiagent.coding;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.runtime.AgentEventBus;
import com.yangbin.yangbinaiagent.runtime.AgentRuntimeEvent;
import com.yangbin.yangbinaiagent.security.UserContext;
import com.yangbin.yangbinaiagent.storage.AccountStorageRegistry;
import com.yangbin.yangbinaiagent.storage.WalSegmentedStore;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.regex.Pattern;

/** Account-local metadata only. Never open a session, candidate or caller-supplied workspace path. */
@Service
public class CodingCheckpointService {
    public record Save(String sessionId, String turnId, Integer stepIndex, Map<String,String> workspaceHashes,
                       String summary, String parentCheckpointId) {}
    public record Fork(String newSessionId, String reason) {}
    public record Checkpoint(String checkpointId, String sessionId, String turnId, int stepIndex,
                             Map<String,String> workspaceHashes, String summary, String parentCheckpointId,
                             String reason, long createdAtMs, String sha256) {
        public Checkpoint {
            workspaceHashes = Collections.unmodifiableMap(new TreeMap<>(workspaceHashes));
        }
    }
    public record Lineage(List<Checkpoint> lineage, boolean integrityVerified) {}
    private record Stored(String ownerId, String projectId, Checkpoint value) {}
    private record Scope(String owner, String project, WalSegmentedStore<Stored> store) {}
    static final int MAX_DEPTH = 64;
    private static final int CAPACITY = 4096;
    private static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern PROTECTED = Pattern.compile("(?i)\\.coding-write-.*|\\.git|\\.ssh|\\.aws|\\.codex|\\.pi|node_modules|"
            + "(?:\\.env|credentials|auth|secrets|con|prn|aux|nul|com[0-9]|lpt[0-9])(?:\\..*)?|.*\\.(?:pem|key|p12|pfx)");
    private final CodingService coding;
    private final AgentEventBus events;
    private final AccountStorageRegistry.Namespace<Stored> namespace;

    public CodingCheckpointService(CodingService coding, AccountStorageRegistry registry, AgentEventBus events) {
        this.coding = coding;
        this.events = events;
        namespace = registry.register("coding-checkpoints", new Codec(), CAPACITY);
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException("Invalid checkpoint");
    }
    private static void label(String id) { require(id != null && id.matches("[\\w-]{1,128}")); }
    private static void validate(Save input) {
        require(input != null && input.stepIndex != null && input.stepIndex >= 0);
        label(input.sessionId);
        label(input.turnId);
        require(input.summary == null || input.summary.length() <= 4096);
        require(input.workspaceHashes != null && input.workspaceHashes.size() <= 256);
        input.workspaceHashes.forEach((file, hash) -> {
            require(hash != null && HASH.matcher(hash).matches());
            require(file != null && file.length() <= 512 && !file.contains("..") && !file.matches("(?s).*[\\p{Cntrl}\\\\:\"<>|?*].*"));
            for (String part : file.split("/", -1)) {
                require(!part.isEmpty() && !part.startsWith("-") && !part.endsWith(".") && !part.endsWith(" ")
                        && !PROTECTED.matcher(part).matches());
            }
        });
    }

    // A private, stable JSON schema independent of HTTP mapper settings. Hash binds owner and project too.
    private static class Codec implements WalSegmentedStore.Codec<Stored> {
        private static final ObjectMapper JSON = new ObjectMapper();
        static String hash(String owner, String project, Checkpoint c) throws IOException {
            var unsigned = new Checkpoint(c.checkpointId, c.sessionId, c.turnId, c.stepIndex, c.workspaceHashes,
                    c.summary, c.parentCheckpointId, c.reason, c.createdAtMs, null);
            try {
                byte[] bytes = JSON.writeValueAsBytes(new Stored(owner, project, unsigned));
                return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            } catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
        }
        public String key(Stored entry) { return entry.value.checkpointId; }
        public long timestampMs(Stored entry) { return entry.value.createdAtMs; }
        public String encode(String owner, Stored entry) throws IOException {
            require(owner.equals(entry.ownerId) && hash(owner, entry.projectId, entry.value).equals(entry.value.sha256));
            return JSON.writeValueAsString(entry);
        }
        public Stored decode(String owner, String json) throws IOException {
            Stored entry = JSON.readValue(json, Stored.class);
            require(json.equals(encode(owner, entry)));
            return entry;
        }
    }

    private Scope scope(String project) throws IOException {
        String owner;
        try { owner = UserContext.current().id(); }
        catch (IllegalStateException absent) { throw new ResponseStatusException(HttpStatus.UNAUTHORIZED); }
        coding.requireOwnedProject(project);
        return new Scope(owner, project, namespace.open(owner));
    }

    private List<Checkpoint> chain(Scope scope, String id) throws IOException {
        var result = new ArrayDeque<Checkpoint>();
        var seen = new HashSet<String>();
        while (id != null) {
            require(AgentRuntimeEvent.validCorrelationId(id));
            if (!seen.add(id) || seen.size() > MAX_DEPTH) throw new IllegalStateException("Invalid lineage");
            var entry = scope.store.get(id).filter(row -> scope.project.equals(row.projectId) && scope.owner.equals(row.ownerId))
                    .orElseThrow(() -> new ResponseStatusException(result.isEmpty() ? HttpStatus.NOT_FOUND : HttpStatus.CONFLICT));
            Checkpoint value = entry.value;
            if (!Codec.hash(scope.owner, scope.project, value).equals(value.sha256)) throw new IllegalStateException("Integrity failure");
            result.addFirst(value);
            id = value.parentCheckpointId;
        }
        return List.copyOf(result);
    }

    public Lineage listLineage(String project, String id) throws IOException {
        var scope = scope(project);
        require(id != null);
        return new Lineage(chain(scope, id), true);
    }
    public Checkpoint saveCheckpoint(String project, Save input) throws IOException {
        var scope = scope(project);
        validate(input);
        return append(scope, input, "", chain(scope, input.parentCheckpointId));
    }
    public Checkpoint forkFromCheckpoint(String project, String id, Fork fork) throws IOException {
        var scope = scope(project);
        require(id != null && fork != null && (fork.reason == null || fork.reason.length() <= 512));
        label(fork.newSessionId);
        var parents = chain(scope, id);
        require(parents.stream().noneMatch(p -> p.sessionId.equals(fork.newSessionId)));
        var source = parents.getLast();
        var input = new Save(fork.newSessionId, source.turnId, source.stepIndex, source.workspaceHashes, source.summary, id);
        var child = append(scope, input, Objects.requireNonNullElse(fork.reason, ""), parents);
        events.publish(new AgentRuntimeEvent(null, null, null, scope.owner, AgentRuntimeEvent.Workspace.CODING,
                AgentRuntimeEvent.Stage.EXECUTION, AgentRuntimeEvent.EventType.CHECKPOINT_FORKED,
                AgentRuntimeEvent.Status.SUCCEEDED, child.createdAtMs, Map.of("count", 1)));
        return child;
    }
    private Checkpoint append(Scope scope, Save input, String reason, List<Checkpoint> parents) throws IOException {
        if (parents.size() >= MAX_DEPTH) throw new IllegalStateException("Lineage limit reached");
        var draft = new Checkpoint(UUID.randomUUID().toString(), input.sessionId, input.turnId, input.stepIndex,
                input.workspaceHashes, Objects.requireNonNullElse(input.summary, ""), input.parentCheckpointId,
                reason, System.currentTimeMillis(), null);
        var value = new Checkpoint(draft.checkpointId, draft.sessionId, draft.turnId, draft.stepIndex,
                draft.workspaceHashes, draft.summary, draft.parentCheckpointId, draft.reason, draft.createdAtMs,
                Codec.hash(scope.owner, scope.project, draft));
        // Never let WAL retention silently evict a parent from an existing branch.
        synchronized (scope.store) {
            if (scope.store.get(value.checkpointId).isPresent() || scope.store.records().size() >= CAPACITY)
                throw new IllegalStateException("Checkpoint store full or duplicate ID");
            scope.store.append(new Stored(scope.owner, scope.project, value));
        }
        return value;
    }
}
