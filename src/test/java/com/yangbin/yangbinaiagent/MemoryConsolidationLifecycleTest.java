package com.yangbin.yangbinaiagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.config.InternalApiTokenFilter;
import com.yangbin.yangbinaiagent.controller.MemoryController;
import com.yangbin.yangbinaiagent.governance.TaskTraceStore;
import com.yangbin.yangbinaiagent.memory.MemoryService;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Durable user decisions remain independent of trace availability and status-only lifecycle changes. */
class MemoryConsolidationLifecycleTest {
    @TempDir Path root;
    private final ObjectMapper json = new ObjectMapper();
    private static final String OLD = "2020-01-01T00:00:00Z", NEW = "2021-01-01T00:00:00Z";
    private record Fixture(MemoryService service, String project, MemoryService.Item old, MemoryService.Item current) {}

    private Fixture fixture() throws Exception {
        var service = new MemoryService(json, root.toString());
        String project = UUID.randomUUID().toString();
        Path folder = root.resolve("admin/projects").resolve(project);
        Files.createDirectories(folder); Files.writeString(folder.resolve("project.json"), "{}");
        service.create(project, new MemoryService.Create(UUID.randomUUID().toString(), "Billing.database.old",
                "Billing uses PostgreSQL PRIVATE_OLD_BODY_WAVE11", "FACT", null, null));
        service.create(project, new MemoryService.Create(UUID.randomUUID().toString(), "Billing.database.current",
                "Billing migrated to CockroachDB PRIVATE_CURRENT_BODY_WAVE11", "FACT", null, null));
        Path file = service.runtimeFile(project); var document = json.readValue(file.toFile(), MemoryService.Document.class);
        var old = document.items.get(0); var current = document.items.get(1);
        old.createdAt = OLD; old.updatedAt = OLD; old.factUpdatedAt = null;
        current.createdAt = NEW; current.updatedAt = NEW; current.factUpdatedAt = null;
        // Schema 1 records made before Wave 11 have no separate fact clock.
        json.writeValue(file.toFile(), document);
        return new Fixture(service, project, old, current);
    }
    private MemoryService.Consolidate command(Fixture f) {
        return new MemoryService.Consolidate(f.current.id, f.old.id, f.old.version, "SUPERSEDED_OBSOLETE");
    }
    private MemoryService.Document document(Fixture f) throws Exception {
        return json.readValue(f.service.runtimeFile(f.project).toFile(), MemoryService.Document.class);
    }
    private MemoryService.Item oldOnDisk(Fixture f) throws Exception {
        return document(f).items.stream().filter(i -> i.id.equals(f.old.id)).findFirst().orElseThrow();
    }
    @SuppressWarnings("unchecked") private List<MemoryService.PublicItem> search(Fixture f, String query) throws Exception {
        return (List<MemoryService.PublicItem>) f.service.search(f.project, query).get("items");
    }

    @Test void successfulRealTraceContainsOnlyOperationalMetadata() throws Exception {
        try (var scope = UserContext.open(UserContext.ADMIN)) {
            var f = fixture(); Path traceRoot = root.resolve("governance");
            var store = new TaskTraceStore(json, traceRoot, Clock.systemUTC());
            ReflectionTestUtils.setField(f.service, "taskTraceStore", store);
            var result = f.service.consolidate(f.project, command(f));
            assertEquals(true, result.get("traceRecorded"));
            var records = store.listTraces("admin", null, 10); assertEquals(1, records.size());
            var record = records.getFirst(); assertEquals("SUCCEEDED", record.status());
            assertNull(record.inputTokens()); assertNull(record.outputTokens()); assertEquals(1, record.spans().size());
            var span = record.spans().getFirst(); assertEquals("memory", span.kind()); assertEquals("store", span.name());
            assertEquals(Map.of("count", 1L, "passed", true), span.meta());
            String trace = Files.readString(traceRoot.resolve("admin/traces.jsonl"));
            for (String privateValue : List.of(f.old.content, f.current.content, f.old.key, f.current.key, f.old.id, f.current.id, f.project))
                assertFalse(trace.contains(privateValue), "Trace leaked memory data");
            assertEquals("ARCHIVED", oldOnDisk(f).status); assertEquals(f.old.content, oldOnDisk(f).content);
        }
    }

    @Test void unavailableRealTraceDoesNotUndoOrMisreportCommittedArchival() throws Exception {
        try (var scope = UserContext.open(UserContext.ADMIN)) {
            var f = fixture(); Path traceRoot = root.resolve("broken-governance");
            var store = new TaskTraceStore(json, traceRoot, Clock.systemUTC());
            // A directory in place of the trace file forces the real store's fail-closed IO path.
            Files.createDirectories(traceRoot.resolve("admin/traces.jsonl"));
            ReflectionTestUtils.setField(f.service, "taskTraceStore", store);
            var result = f.service.consolidate(f.project, command(f));
            assertEquals("ARCHIVED", result.get("status")); assertEquals(false, result.get("traceRecorded"));
            var archived = oldOnDisk(f); assertEquals("ARCHIVED", archived.status); assertEquals(2, archived.version);
            assertEquals(f.current.id, archived.supersededBy); assertEquals(f.old.content, archived.content);
            var reopened = new MemoryService(json, root.toString());
            assertFalse(json.writeValueAsString(reopened.search(f.project, "Billing")).contains(f.old.content));
            assertThrows(IllegalStateException.class, () -> reopened.consolidate(f.project, command(f)));
        }
    }

    @Test void archivedFactRestorationDoesNotReverseTheCorrectionOrder() throws Exception {
        try (var scope = UserContext.open(UserContext.ADMIN)) {
            var f = fixture(); f.service.consolidate(f.project, command(f));
            var archived = oldOnDisk(f); assertEquals(OLD, archived.factUpdatedAt);
            assertTrue(Instant.parse(archived.updatedAt).isAfter(Instant.parse(NEW)));
            var restored = f.service.update(f.project, archived.id, new MemoryService.Update(archived.version,
                    archived.key, archived.content, archived.kind, "ACTIVE"));
            assertEquals(OLD, restored.factUpdatedAt); assertEquals(3, restored.version);
            assertEquals(f.current.id, search(f, "Billing").getFirst().id());
            assertTrue(search(f, "Billing").stream().noneMatch(i -> i.id().equals(f.old.id)));
            var candidate = f.service.graph(f.project).consolidations().stream()
                    .filter(c -> c.reasonType().equals("SUPERSEDED_OBSOLETE")).findFirst().orElseThrow();
            assertEquals(f.old.id, candidate.archiveItemId()); assertEquals(f.current.id, candidate.keepItemId());
            assertEquals(f.current.id, oldOnDisk(f).supersededBy); // The original user decision remains auditable.
        }
    }

    @Test void explicitFactEditAdvancesItsClockAndCanCorrectThePreviouslyKeptFact() throws Exception {
        try (var scope = UserContext.open(UserContext.ADMIN)) {
            var f = fixture(); f.service.consolidate(f.project, command(f));
            var archived = oldOnDisk(f);
            var corrected = f.service.update(f.project, archived.id, new MemoryService.Update(archived.version,
                    archived.key, "Billing migrated to YugabyteDB USER_CONFIRMED_CORRECTION", archived.kind, "ACTIVE"));
            assertEquals(corrected.updatedAt, corrected.factUpdatedAt);
            assertTrue(Instant.parse(corrected.factUpdatedAt).isAfter(Instant.parse(NEW)));
            assertEquals(f.old.id, search(f, "Billing").getFirst().id());
            assertEquals(corrected.content, search(f, "Billing").getFirst().content());
            assertEquals(f.current.id, oldOnDisk(f).supersededBy); // Historical audit metadata is preserved.
        }
    }

    @Test void ordinaryArchiveAndRestoreOfLegacyRecordPreservesItsFactClock() throws Exception {
        try (var scope = UserContext.open(UserContext.ADMIN)) {
            var f = fixture();
            var archived = f.service.update(f.project, f.old.id, new MemoryService.Update(1,
                    f.old.key, f.old.content, f.old.kind, "ARCHIVED"));
            assertEquals(OLD, archived.factUpdatedAt);
            var restored = f.service.update(f.project, archived.id, new MemoryService.Update(2,
                    archived.key, archived.content, archived.kind, "ACTIVE"));
            assertEquals(OLD, restored.factUpdatedAt); assertEquals(f.current.id, search(f, "Billing").getFirst().id());
        }
    }

    @Test void confirmedCandidateCorrectionAdvancesTheFactClock() throws Exception {
        try (var scope = UserContext.open(UserContext.ADMIN)) {
            var f = fixture(); String session = UUID.randomUUID().toString(), turn = UUID.randomUUID().toString();
            Path sessions = root.resolve("admin/sessions"); Files.createDirectories(sessions);
            json.writeValue(sessions.resolve(session + ".json").toFile(), Map.of("projectId", f.project, "turns", List.of(Map.of("id", turn))));
            f.service.settings(f.project, new MemoryService.Settings(document(f).revision, true, true));
            assertEquals(1, f.service.proposeUser(f.project, session, turn, "请记住：Billing.database.old改为YugabyteDB"));
            var pending = document(f).candidates.getFirst();
            assertEquals(f.old.id, pending.targetId);
            f.service.decideCandidate(f.project, pending.id, new MemoryService.CandidateDecision(document(f).revision,
                    pending.version, pending.targetVersion, true));
            var corrected = oldOnDisk(f); assertEquals("YugabyteDB", corrected.content);
            assertEquals(corrected.updatedAt, corrected.factUpdatedAt);
            assertTrue(Instant.parse(corrected.factUpdatedAt).isAfter(Instant.parse(NEW)));
            assertEquals(f.old.id, search(f, "Billing").getFirst().id());
        }
    }

    @Test void originalFourFieldHttpRequestWorksWithoutKeepVersionOnBothRoutes() throws Exception {
        try (var scope = UserContext.open(UserContext.ADMIN)) {
            for (String prefix : List.of("/ai/projects/", "/ai/coding/projects/")) {
                var f = fixture(); String auth = "wave11-lifecycle-fixture";
                var mvc = MockMvcBuilders.standaloneSetup(new MemoryController(f.service)).addFilters(new InternalApiTokenFilter(auth)).build();
                mvc.perform(post(prefix + f.project + "/memory/consolidate")
                                .header("X-Internal-Token", auth).header("X-User-Id", "admin").header("X-User-Role", "admin")
                                .contentType("application/json").content(json.writeValueAsBytes(Map.of("keepId", f.current.id,
                                        "archiveId", f.old.id, "archiveVersion", 1, "reasonType", "SUPERSEDED_OBSOLETE"))))
                        .andExpect(status().isOk()).andExpect(jsonPath("$.archiveItem.status").value("ARCHIVED"))
                        .andExpect(jsonPath("$.archiveItem.version").value(2)).andExpect(jsonPath("$.traceRecorded").value(false));
            }
        }
    }
}
