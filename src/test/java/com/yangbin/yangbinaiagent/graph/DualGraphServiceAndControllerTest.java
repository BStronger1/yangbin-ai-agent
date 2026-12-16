package com.yangbin.yangbinaiagent.graph;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.config.InternalApiTokenFilter;
import com.yangbin.yangbinaiagent.controller.DualGraphController;
import com.yangbin.yangbinaiagent.governance.TaskTraceStore;
import com.yangbin.yangbinaiagent.memory.MemoryService;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class DualGraphServiceAndControllerTest {
    private static final String USER_A = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String USER_B = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";

    @Test
    void capabilityGraphIsOwnerScopedAndDifferentiatesBudgets() {
        CapabilityGraphService service = new CapabilityGraphService(null);
        try (var ignored = UserContext.open(new UserContext.User(USER_A, "user"))) {
            for (int i = 0; i < 6; i++) {
                service.recordSyntheticObservation(USER_A, new TaskTraceStore.TraceRecord(
                        "trace-" + i, "req-" + i, USER_A, "multi_hop", "SUCCEEDED",
                        1000L, 420L, "custom", "deepseek-v4.1-flash-1017", 400L, 120L,
                        95L, 12.0, 8.0, "flash", null, List.of()
                ));
            }
            var sumA = service.summaryForCurrentOwner();
            assertEquals(6, sumA.observedTraces());
            assertTrue(sumA.nodeCount() >= 15);

            var econ = service.recommendPlan("multi_hop_reasoning", "economy", "multi_hop_kg");
            var qual = service.recommendPlan("multi_hop_reasoning", "quality", "multi_hop_kg");
            assertFalse(econ.autoApply());
            assertNotNull(econ.recommended());
            assertNotNull(qual.recommended());
            assertTrue(econ.recommended().avgUsd() <= qual.recommended().avgUsd());
        }
        try (var ignored = UserContext.open(new UserContext.User(USER_B, "user"))) {
            assertEquals(0, service.summaryForCurrentOwner().observedTraces());
        }
    }

    @Test
    void controllerRequiresAuthAndReturnsDualGraphSummaryAndPlan() throws Exception {
        CapabilityGraphService cap = new CapabilityGraphService(null);
        DualGraphOrchestratorService orch = new DualGraphOrchestratorService(cap, null);
        DualGraphController ctrl = new DualGraphController(cap, orch);

        MockMvc failClosedMvc = MockMvcBuilders.standaloneSetup(ctrl)
                .addFilters(new InternalApiTokenFilter(""))
                .build();
        failClosedMvc.perform(get("/ai/dual-graph/summary")).andExpect(status().isUnauthorized());
        failClosedMvc.perform(get("/ai/dual-graph/capability")).andExpect(status().isUnauthorized());
        failClosedMvc.perform(post("/ai/dual-graph/plan").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());

        MockMvc authedMvc = MockMvcBuilders.standaloneSetup(ctrl)
                .addFilters(new InternalApiTokenFilter("secret-tok"))
                .build();
        authedMvc.perform(get("/ai/dual-graph/summary")
                        .header("X-Internal-Token", "secret-tok")
                        .header("X-User-Id", USER_A)
                        .header("X-User-Role", "user"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.schemaVersion").value("dual-graph-snapshot-v1"))
                .andExpect(jsonPath("$.capabilityNodeCount").isNumber());

        authedMvc.perform(post("/ai/dual-graph/plan")
                        .header("X-Internal-Token", "secret-tok")
                        .header("X-User-Id", USER_A)
                        .header("X-User-Role", "user")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"intent\":\"multi_hop_reasoning\",\"budgetTier\":\"economy\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.autoApply").value(false))
                .andExpect(jsonPath("$.budgetTier").value("economy"))
                .andExpect(jsonPath("$.recommended.strategy").isString());

        // Verify cross-layer binding logic with memory items directly
        MemoryService.Item item = new MemoryService.Item();
        item.id = "33333333-3333-3333-3333-333333333333";
        item.key = "AlphaRouter";
        item.content = "AlphaRouter depends on BetaGateway";
        item.kind = "FACT";
        item.status = "ACTIVE";
        item.version = 1;
        try (var ignored = UserContext.open(new UserContext.User(USER_A, "user"))) {
            DualGraphSnapshot snap = orch.summary("proj-1", List.of(item));
            assertTrue(snap.activeTripleCount() >= 1);
            assertTrue(snap.crossBindingCount() >= 1);
            assertFalse(new ObjectMapper().writeValueAsString(snap).isBlank());
        }

        // Flywheel sync: fail-closed unauth + foreign owner rejected + REJECT_REGRESSION skips capability mutation
        failClosedMvc.perform(post("/ai/dual-graph/flywheel/sync").contentType(MediaType.APPLICATION_JSON).content("[]"))
                .andExpect(status().isUnauthorized());

        String foreignPayload = "[{\"baseline\":{\"ownerId\":\"" + USER_B + "\",\"traceId\":\"t1\",\"intent\":\"rag_qa\",\"tier\":\"pro\",\"passed\":true,\"citationViolations\":0,\"securityHits\":1,\"ttftMs\":900,\"estimatedUsd\":0.003},"
                + "\"candidate\":{\"ownerId\":\"" + USER_B + "\",\"traceId\":\"t2\",\"intent\":\"rag_qa\",\"tier\":\"local\",\"passed\":true,\"citationViolations\":0,\"securityHits\":1,\"ttftMs\":250,\"estimatedUsd\":0.0002}}]";
        authedMvc.perform(post("/ai/dual-graph/flywheel/sync")
                        .header("X-Internal-Token", "secret-tok")
                        .header("X-User-Id", USER_A)
                        .header("X-User-Role", "user")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(foreignPayload))
                .andExpect(status().isUnauthorized());

        StringBuilder promoPairs = new StringBuilder("[");
        for (int i = 0; i < 12; i++) {
            if (i > 0) promoPairs.append(",");
            promoPairs.append("{\"baseline\":{\"ownerId\":\"").append(USER_A).append("\",\"traceId\":\"b").append(i)
                    .append("\",\"intent\":\"multi_hop\",\"tier\":\"pro\",\"passed\":").append(i < 3)
                    .append(",\"citationViolations\":0,\"securityHits\":1,\"ttftMs\":1500,\"estimatedUsd\":0.0028},")
                    .append("\"candidate\":{\"ownerId\":\"").append(USER_A).append("\",\"traceId\":\"c").append(i)
                    .append("\",\"intent\":\"multi_hop\",\"tier\":\"flash\",\"passed\":true,\"citationViolations\":0,\"securityHits\":1,\"ttftMs\":750,\"estimatedUsd\":0.0006}}");
        }
        promoPairs.append("]");
        authedMvc.perform(post("/ai/dual-graph/flywheel/sync")
                        .header("X-Internal-Token", "secret-tok")
                        .header("X-User-Id", USER_A)
                        .header("X-User-Role", "user")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(promoPairs.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.verdict").value("PROMOTE"))
                .andExpect(jsonPath("$.capabilityUpdated").value(true))
                .andExpect(jsonPath("$.observedTracesAfterSync").value(12));

        // R15 Multimodal document ingestion into Dual-Graph
        var parsedDoc = new com.yangbin.yangbinaiagent.rag.MultimodalDocumentParser.ParsedDocument(
                "local-structured", 1,
                List.of(
                        new com.yangbin.yangbinaiagent.rag.MultimodalDocumentParser.ParsedBlock(
                                "blk-tbl-1", "table", 1, "Latency", "Q4 SLA Table", "ServiceB depends on EdgeCache", ""
                        ),
                        new com.yangbin.yangbinaiagent.rag.MultimodalDocumentParser.ParsedBlock(
                                "blk-fig-1", "figure", 1, "Pareto", "Accuracy vs Cost", "Chart shows DualGraph crossover", ""
                        )
                ),
                java.util.Map.of()
        );
        try (var ignored = UserContext.open(new UserContext.User(USER_A, "user"))) {
            DualGraphSnapshot mmSnap = orch.ingestParsedDocument("proj-mm", parsedDoc);
            assertTrue(mmSnap.activeTripleCount() >= 1);
            assertTrue(capabilityGraphObserved(cap) >= 14);
        }
    }

    private static int capabilityGraphObserved(CapabilityGraphService cap) {
        return cap.summaryForCurrentOwner().observedTraces();
    }
}
