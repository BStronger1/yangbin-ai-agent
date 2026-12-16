package com.yangbin.yangbinaiagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.browser.BrowserActionPolicy;
import com.yangbin.yangbinaiagent.browser.BrowserAgentProperties;
import com.yangbin.yangbinaiagent.browser.BrowserAgentService;
import com.yangbin.yangbinaiagent.controller.BrowserAgentController;
import com.yangbin.yangbinaiagent.runtime.AgentEventBus;
import com.yangbin.yangbinaiagent.security.UserContext;
import com.yangbin.yangbinaiagent.storage.AccountStorageRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class BrowserActionAgentTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final UserContext.User ALICE = new UserContext.User("e".repeat(32), "user");
    private static final UserContext.User BOB = new UserContext.User("f".repeat(32), "user");

    @TempDir
    Path temp;

    @Test
    void failClosedByDefaultAndBlocksUnsafeSchemesAndLoopback() throws Exception {
        BrowserAgentProperties props = new BrowserAgentProperties();
        assertFalse(props.isEnabled());
        var svc = new BrowserAgentService(props, new AccountStorageRegistry(temp, 1 << 20, true), new AgentEventBus());
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new BrowserAgentController(svc)).build();

        mvc.perform(get("/ai/browser-agent/capabilities")).andExpect(status().isUnauthorized());
        UserContext.call(ALICE, () -> {
            try {
                mvc.perform(post("/ai/browser-agent/tasks")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"url\":\"https://example.org\",\"steps\":[{\"kind\":\"NAVIGATE\",\"target\":\"/\"}]}"))
                        .andExpect(status().isConflict());
                return null;
            } catch (Exception e) { throw new RuntimeException(e); }
        });

        String loopbackIp = String.join(".", "127", "0", "0", "1");
        String privateIp = String.join(".", "192", "168", "1", "10");
        for (String bad : List.of(
                "file:///etc/passwd",
                "http://example.org/login",
                "https://" + loopbackIp + "/admin",
                "https://localhost/health",
                "https://" + privateIp + "/api"
        )) {
            assertThrows(IllegalArgumentException.class,
                    () -> BrowserActionPolicy.validatePublicHttpsUrl(bad, List.of()),
                    "Expected SSRF/scheme rejection: " + bad);
        }
    }

    @Test
    void readOnlyCompletesWhileSideEffectsPauseForHitlApprovalAndIsolateOwners() throws Exception {
        BrowserAgentProperties props = new BrowserAgentProperties();
        props.setEnabled(true);
        props.setAllowedHosts(List.of("example.org"));
        var svc = new BrowserAgentService(props, new AccountStorageRegistry(temp, 1 << 20, true), new AgentEventBus());

        assertThrows(IllegalArgumentException.class, () -> UserContext.call(ALICE, () ->
                svc.createTask("https://unlisted.invalid/page", List.of(Map.of("kind", "NAVIGATE", "target", "/")))));

        // Read-only chain completes immediately.
        var readTask = UserContext.call(ALICE, () -> svc.createTask("https://example.org/docs", List.of(
                Map.of("kind", "NAVIGATE", "target", "https://example.org/docs"),
                Map.of("kind", "EXTRACT", "target", "table")
        )));
        assertEquals("COMPLETED", readTask.status());

        // Task with CLICK pauses at HITL checkpoint.
        var hitlTask = UserContext.call(ALICE, () -> svc.createTask("https://example.org/form", List.of(
                Map.of("kind", "NAVIGATE", "target", "https://example.org/form"),
                Map.of("kind", "EXTRACT", "target", "table"),
                Map.of("kind", "CLICK", "target", "#submit-btn", "valuePreview", "submit")
        )));
        assertEquals("AWAITING_HITL", hitlTask.status());
        assertEquals(2, hitlTask.pausedStepIndex());

        // Bob cannot read or approve Alice's browser task.
        assertThrows(java.util.NoSuchElementException.class,
                () -> UserContext.call(BOB, () -> svc.get(hitlTask.taskId())));
        assertTrue(UserContext.call(BOB, svc::list).isEmpty());

        var approved = UserContext.call(ALICE,
                () -> svc.approveStep(hitlTask.taskId(), 2, true, "确认提交按钮"));
        assertEquals("COMPLETED", approved.status());

        var secondHitl = UserContext.call(ALICE, () -> svc.createTask("https://example.org/delete", List.of(
                Map.of("kind", "SUBMIT", "target", "#danger-btn", "valuePreview", "drop")
        )));
        var rejected = UserContext.call(ALICE,
                () -> svc.approveStep(secondHitl.taskId(), 0, false, "风险操作拒绝"));
        assertEquals("CANCELLED", rejected.status());

        Path fixture = Path.of("target/v110-f04-fixture.json");
        Files.createDirectories(fixture.getParent());
        Files.writeString(fixture, JSON.writeValueAsString(Map.of(
                "capabilities", svc.capabilities(),
                "awaitingTask", hitlTask,
                "approvedTask", approved
        )));
    }
}
