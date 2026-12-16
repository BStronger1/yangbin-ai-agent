package com.yangbin.yangbinaiagent.work;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.controller.WorkDagController;
import com.yangbin.yangbinaiagent.security.UserContext;
import com.yangbin.yangbinaiagent.work.WorkDagBundleService.VisualNodeSpec;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class VisualDagBundleTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final UserContext.User USER = new UserContext.User("c".repeat(32), "user");

    @Test
    void validatesExportsImportsRejectsCyclesAndTamperedSha256() throws Exception {
        var service = new WorkDagBundleService();
        List<VisualNodeSpec> specs = List.of(
                new VisualNodeSpec("planner", "planner", List.of(), null, 30, 120, "balanced", 0.05, false),
                new VisualNodeSpec("researcher", "researcher", List.of("planner"), null, 220, 60, "balanced", 0.08, false),
                new VisualNodeSpec("analyst", "analyst", List.of("planner"), null, 220, 180, "pro", 0.12, true),
                new VisualNodeSpec("synthesizer", "synthesizer", List.of("researcher", "analyst"), null, 420, 120, "pro", 0.15, false),
                new VisualNodeSpec("verifier", "verifier", List.of("synthesizer"), null, 590, 120, "economy", 0.01, false)
        );

        var summary = service.validate("研究协作包", "5 节点带 HITL", specs);
        assertTrue(summary.valid());
        assertEquals(4, summary.layerCount());
        assertEquals(1, summary.hitlCount());
        assertEquals(0.41, summary.totalBudgetCap(), 1e-4);

        var bundle = service.exportBundle("研究协作包", "5 节点带 HITL", specs);
        var imported = service.importBundle(bundle);
        assertEquals(bundle.bundleSha256(), imported.bundleSha256());

        // Tampered digest fails closed.
        var tampered = new WorkDagBundleService.WorkflowBundle(
                bundle.formatVersion(), bundle.name(), "tampered", bundle.nodes(), bundle.bundleSha256(), bundle.exportedAtMs());
        assertThrows(IllegalArgumentException.class, () -> service.importBundle(tampered));

        // Cycle rejected.
        List<VisualNodeSpec> cyclic = List.of(
                new VisualNodeSpec("a", "researcher", List.of("b"), null, 10, 10, "balanced", 0.05, false),
                new VisualNodeSpec("b", "analyst", List.of("a"), null, 100, 10, "balanced", 0.05, false)
        );
        assertThrows(IllegalArgumentException.class, () -> service.validate("cyclic", "", cyclic));

        // Verifier must depend on synthesizer.
        List<VisualNodeSpec> badVerifier = List.of(
                new VisualNodeSpec("planner", "planner", List.of(), null, 10, 10, "balanced", 0.05, false),
                new VisualNodeSpec("verifier", "verifier", List.of("planner"), null, 100, 10, "economy", 0.01, false)
        );
        assertThrows(IllegalArgumentException.class, () -> service.validate("bad", "", badVerifier));

        // MockMvc HTTP endpoint test + fixture export.
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new WorkDagController(null, service)).build();
        mvc.perform(post("/ai/work/dag/bundles/validate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"unauth\",\"nodes\":[]}"))
                .andExpect(status().isUnauthorized());

        String valJson = UserContext.call(USER, () -> {
            try {
                return mvc.perform(post("/ai/work/dag/bundles/validate")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(JSON.writeValueAsString(Map.of("name", "研究协作包", "description", "test", "nodes", specs))))
                        .andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString();
            } catch (Exception e) { throw new RuntimeException(e); }
        });
        assertTrue(valJson.contains("\"valid\":true"));

        Path fixture = Path.of("target/v110-f02-fixture.json");
        Files.createDirectories(fixture.getParent());
        Files.writeString(fixture, JSON.writeValueAsString(Map.of("validation", summary, "bundle", bundle)));
    }
}
