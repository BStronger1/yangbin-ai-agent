package com.yangbin.yangbinaiagent.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.config.InternalApiTokenFilter;
import com.yangbin.yangbinaiagent.governance.TaskTraceStore;
import com.yangbin.yangbinaiagent.rag.CitationVerifier;
import com.yangbin.yangbinaiagent.security.UserContext;
import com.yangbin.yangbinaiagent.work.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.net.URI;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class WorkDagControllerTest {
    private static final String A = "a".repeat(32), B = "b".repeat(32), TOKEN = "wave7-local-fixture-token";
    private static final String BASE = "/api/ai/work/dag/runs";
    @TempDir Path root;
    private final ObjectMapper json = new ObjectMapper();
    private WorkDagOrchestrator engine;
    private MockMvc mvc;
    private final AtomicInteger calls = new AtomicInteger();

    @BeforeEach void setup() throws Exception {
        install(context -> {
            calls.incrementAndGet();
            if (context.node().role().equals("researcher"))
                return new WorkDagExecutor.Result("检索完成", List.of(new CitationVerifier.EvidenceChunk("1", "fixture", "Alpha latency 20 ms.")));
            return new WorkDagExecutor.Result(context.node().role().equals("synthesizer") || context.node().role().equals("reviser")
                    ? "Alpha latency 20 ms [资料1]。" : "任务结构与材料分析");
        });
    }
    @AfterEach void close() { engine.close(); }
    private void install(WorkDagExecutor executor) throws Exception {
        if (engine != null) engine.close();
        engine = new WorkDagOrchestrator(json, root.resolve("work"), executor, new CitationVerifier(),
                new TaskTraceStore(json, root.resolve("traces"), Clock.systemUTC()));
        mvc = mvc(TOKEN);
    }
    private MockMvc mvc(String token) {
        return MockMvcBuilders.standaloneSetup(new WorkDagController(engine)).addFilters(new InternalApiTokenFilter(token)).build();
    }
    private MockHttpServletRequestBuilder auth(MockHttpServletRequestBuilder request, String owner) {
        return request.contextPath("/api").header("X-Internal-Token", TOKEN).header("X-User-Id", owner).header("X-User-Role", "user");
    }
    private JsonNode submit(Object input) throws Exception {
        var result = mvc.perform(auth(post(BASE), A).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(input)))
                .andExpect(status().isOk()).andReturn();
        return json.readTree(result.getResponse().getContentAsString());
    }
    private WorkDagRun await(String runId) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        try (var ignored = UserContext.open(new UserContext.User(A, "user"))) {
            WorkDagRun run;
            do {
                run = engine.get(A, runId);
                if (!run.status().equals("RUNNING")) return run;
                Thread.sleep(10);
            } while (System.nanoTime() < deadline);
            throw new AssertionError("Local fixture DAG did not settle");
        }
    }
    private static List<WorkDagNode> single() { return List.of(new WorkDagNode("planner", "planner", List.of())); }

    @Test void defaultTemplateRunsAndReadApiExposesOwnerBoundNodesAndQualityReport() throws Exception {
        var created = submit(Map.of("requestId", "default-template", "prompt", "分析 Alpha latency benchmark"));
        String runId = created.path("runId").asText();
        var completed = await(runId);
        assertThat(completed.status()).isEqualTo("SUCCEEDED");
        assertThat(completed.nodes()).hasSize(6);
        assertThat(completed.verification()).isNotNull();
        mvc.perform(auth(get(BASE + "/" + runId), A)).andExpect(status().isOk())
                .andExpect(jsonPath("$.ownerId").value(A)).andExpect(jsonPath("$.nodes.length()").value(6))
                .andExpect(jsonPath("$.verification.faithfulnessScore").isNumber());
        mvc.perform(auth(get(BASE), A)).andExpect(status().isOk()).andExpect(jsonPath("$[0].runId").value(runId));
    }

    @Test void requestIdIsIdempotentAndBodyCannotOverrideAuthenticatedOwner() throws Exception {
        var input = Map.of("requestId", "stable-request", "prompt", "任务", "nodes", single(), "ownerId", B);
        String runId = submit(input).path("runId").asText(); await(runId);
        assertThat(submit(input).path("runId").asText()).isEqualTo(runId);
        assertThat(calls.get()).isEqualTo(1);
        mvc.perform(auth(get(BASE + "/" + runId), A)).andExpect(status().isOk()).andExpect(jsonPath("$.ownerId").value(A));
        mvc.perform(auth(post(BASE), A).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("requestId", "stable-request", "prompt", "不同任务", "nodes", single()))))
                .andExpect(status().isConflict());
    }

    @Test void authenticatedForeignOwnerCannotReadRetryCancelOrListAnotherOwnersRun() throws Exception {
        String runId = submit(Map.of("requestId", "owner-bound", "prompt", "任务", "nodes", single())).path("runId").asText();
        await(runId);
        mvc.perform(auth(get(BASE), B)).andExpect(status().isOk()).andExpect(content().json("[]"));
        for (var request : List.of(get(BASE + "/" + runId), post(BASE + "/" + runId + "/nodes/planner/retry"), post(BASE + "/" + runId + "/cancel")))
            mvc.perform(auth(request, B)).andExpect(status().isNotFound());
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test void allEndpointsRequireAuthWithConfiguredAndBlankTokenAndDirectControllerContext() throws Exception {
        for (var request : List.of(get(BASE), get(BASE + "/missing"), post(BASE), post(BASE + "/missing/cancel"), post(BASE + "/missing/nodes/planner/retry")))
            mvc.perform(request.contextPath("/api")).andExpect(status().isUnauthorized());
        var local = mvc("");
        for (var request : List.of(get(BASE), get(BASE + "/missing"), post(BASE), post(BASE + "/missing/cancel"), post(BASE + "/missing/nodes/planner/retry")))
            local.perform(request.contextPath("/api")).andExpect(status().isUnauthorized());
        var direct = MockMvcBuilders.standaloneSetup(new WorkDagController(engine)).build();
        direct.perform(get(BASE).contextPath("/api")).andExpect(status().isUnauthorized());
        mvc.perform(get(BASE).contextPath("/api").header("X-Internal-Token", "wrong").header("X-User-Id", A).header("X-User-Role", "user"))
                .andExpect(status().isUnauthorized());
    }

    @Test void decodedAndMatrixDagPathsCannotInheritDevelopmentAdministrator() throws Exception {
        var local = mvc("");
        for (String path : List.of("/api/ai/work/dag;r=1/runs", "/api/ai/work;ignored/dag/runs", "/api/ai;ignored/work/dag/runs",
                "/api/ai/work/%64ag/runs", "/api/ai/%77ork/dag/runs", "/api/%61i/work/dag/runs", "/api/ai/work/dag/runs;ignored=%2F"))
            local.perform(get(URI.create(path)).contextPath("/api")).andExpect(status().isUnauthorized());
    }

    @Test void graphValidationRejectsBadPlansBeforeAnyRoleRuns() throws Exception {
        for (Object input : List.of(
                Map.of("requestId", "cycle", "prompt", "任务", "nodes", List.of(new WorkDagNode("p", "planner", List.of("a")), new WorkDagNode("a", "analyst", List.of("p")))),
                Map.of("requestId", "dangling", "prompt", "任务", "nodes", List.of(new WorkDagNode("p", "planner", List.of("missing")))),
                Map.of("requestId", "both", "prompt", "任务", "nodes", single(), "plan", new WorkDagPlan(single())),
                Map.of("requestId", "empty", "prompt", "任务", "nodes", List.of())))
            mvc.perform(auth(post(BASE), A).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(input))).andExpect(status().isBadRequest());
        assertThat(calls.get()).isZero();
    }

    @Test void retryEndpointRunsOnlyFailedNodeAndUnstartedDownstream() throws Exception {
        var planner = new AtomicInteger(); var analyst = new AtomicInteger(); var synth = new AtomicInteger();
        install(context -> switch (context.node().role()) {
            case "planner" -> { planner.incrementAndGet(); yield new WorkDagExecutor.Result("拆解完成"); }
            case "analyst" -> { if (analyst.incrementAndGet() == 1) throw new IllegalStateException("provider-secret-body"); yield new WorkDagExecutor.Result("分析完成"); }
            default -> { synth.incrementAndGet(); yield new WorkDagExecutor.Result("综合完成"); }
        });
        var nodes = List.of(new WorkDagNode("planner", "planner", List.of()), new WorkDagNode("analyst", "analyst", List.of("planner")),
                new WorkDagNode("synthesizer", "synthesizer", List.of("analyst")));
        String runId = submit(Map.of("requestId", "partial-retry", "prompt", "任务", "nodes", nodes)).path("runId").asText();
        assertThat(await(runId).status()).isEqualTo("PARTIAL_FAILED");
        mvc.perform(auth(post(BASE + "/" + runId + "/nodes/planner/retry"), A)).andExpect(status().isConflict());
        mvc.perform(auth(post(BASE + "/" + runId + "/nodes/analyst/retry"), A)).andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("provider-secret-body"))));
        assertThat(await(runId).status()).isEqualTo("SUCCEEDED");
        assertThat(planner.get()).isEqualTo(1); assertThat(analyst.get()).isEqualTo(2); assertThat(synth.get()).isEqualTo(1);
        mvc.perform(auth(post(BASE + "/" + runId + "/nodes/analyst/retry"), A)).andExpect(status().isConflict());
    }

    @Test void cancelEndpointInterruptsRunningNodeAndCancelsUnstartedDownstream() throws Exception {
        var entered = new CountDownLatch(1); var interrupted = new CountDownLatch(1);
        install(context -> {
            entered.countDown();
            try { new CountDownLatch(1).await(); }
            catch (InterruptedException cancelled) { interrupted.countDown(); throw cancelled; }
            return new WorkDagExecutor.Result("unreachable");
        });
        var nodes = List.of(new WorkDagNode("planner", "planner", List.of()), new WorkDagNode("analyst", "analyst", List.of("planner")));
        String runId = submit(Map.of("requestId", "cancel-running", "prompt", "任务", "nodes", nodes)).path("runId").asText();
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        mvc.perform(auth(post(BASE + "/" + runId + "/cancel"), A)).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CANCELLED"));
        assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(await(runId).nodes()).allMatch(node -> node.status().equals("CANCELLED"));
    }
}
