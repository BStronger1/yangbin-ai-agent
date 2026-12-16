package com.yangbin.yangbinaiagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.controller.MemoryController;
import com.yangbin.yangbinaiagent.memory.MemoryHierarchyService;
import com.yangbin.yangbinaiagent.memory.MemoryHierarchyService.Tier;
import com.yangbin.yangbinaiagent.security.UserContext;
import com.yangbin.yangbinaiagent.storage.AccountStorageRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class HmmemHierarchyAndVaultTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final UserContext.User ALICE = new UserContext.User("7".repeat(32), "user");
    private static final UserContext.User BOB = new UserContext.User("8".repeat(32), "user");

    @TempDir
    Path temp;

    @Test
    void enforcesThreeTierScopeExplicitPromotionPiiScrubbingAndObsidianJsonLdRoundTrip() throws Exception {
        var svc = new MemoryHierarchyService(new AccountStorageRegistry(temp, 1 << 20, true));

        var sessionMem = UserContext.call(ALICE, () -> svc.upsert(
                "proj-a", "turn-11", Tier.SESSION, "临时变量", "当前仅 proj-a 使用局部缓存", 0.50, List.of("cache")));
        var projectMem = UserContext.call(ALICE, () -> svc.upsert(
                "proj-b", "turn-22", Tier.PROJECT, "联系方式记录",
                "联系 alice@example.com 检查 HMMEM 门控", 0.70, List.of("hmmem")));

        // proj-a should NOT see proj-b memory before explicit GLOBAL promotion.
        assertEquals(1, UserContext.call(ALICE, () -> svc.list("proj-a", null)).size());

        var promoted = UserContext.call(ALICE, () -> svc.promote(sessionMem.memoryId(), Tier.GLOBAL_PERSONA));
        assertEquals(Tier.GLOBAL_PERSONA, promoted.tier());
        var pinned = UserContext.call(ALICE, () -> svc.togglePin(promoted.memoryId(), true));
        assertTrue(pinned.pinned());

        // Now proj-b sees both its PROJECT item and the promoted GLOBAL_PERSONA item.
        assertEquals(2, UserContext.call(ALICE, () -> svc.list("proj-b", null)).size());

        // Cross-account isolation.
        assertTrue(UserContext.call(BOB, () -> svc.list("proj-b", null)).isEmpty());

        // Obsidian Markdown Vault & JSON-LD exports scrub PII automatically.
        String vault = UserContext.call(ALICE, () -> svc.exportObsidianVault("proj-b"));
        String jsonLd = UserContext.call(ALICE, () -> svc.exportJsonLd("proj-b"));
        assertTrue(vault.contains("tier: GLOBAL_PERSONA"));
        assertFalse(vault.contains("alice@example.com"));
        assertTrue(vault.contains("[REDACTED]"));
        assertTrue(jsonLd.contains("\"@graph\""));
        assertFalse(jsonLd.contains("alice@example.com"));

        // Path traversal rejected on import; clean Vault imports back with provenance preserved.
        assertThrows(IllegalArgumentException.class,
                () -> UserContext.call(ALICE, () -> svc.importObsidianVault("proj-c", "---\ntier: PROJECT\n---\n# Hack\n../../etc/passwd")));
        var imported = UserContext.call(ALICE, () -> svc.importObsidianVault("proj-c", vault));
        assertEquals(2, imported.size());
        assertEquals("turn-11", imported.get(0).sourceTurnId());

        MockMvc mvc = MockMvcBuilders.standaloneSetup(new MemoryController(null, svc)).build();
        mvc.perform(get("/ai/memory/hierarchy")).andExpect(status().isUnauthorized());

        Path fixture = Path.of("target/v110-f08-fixture.json");
        Files.createDirectories(fixture.getParent());
        Files.writeString(fixture, JSON.writeValueAsString(Map.of(
                "items", List.of(pinned, projectMem),
                "promoted", promoted,
                "vaultMarkdown", vault,
                "jsonLd", jsonLd
        )));
    }
}
