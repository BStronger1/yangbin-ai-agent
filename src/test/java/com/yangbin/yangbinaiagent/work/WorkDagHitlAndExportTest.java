package com.yangbin.yangbinaiagent.work;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.itextpdf.kernel.pdf.PdfDocument;
import com.itextpdf.kernel.pdf.PdfReader;
import com.itextpdf.kernel.pdf.canvas.parser.PdfTextExtractor;
import com.yangbin.yangbinaiagent.config.InternalApiTokenFilter;
import com.yangbin.yangbinaiagent.controller.WorkDagController;
import com.yangbin.yangbinaiagent.rag.CitationVerifier;
import com.yangbin.yangbinaiagent.runtime.AgentEventBus;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.ByteArrayInputStream;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class WorkDagHitlAndExportTest {
    static final String OWNER = "a".repeat(32), OTHER = "b".repeat(32), BASE = "/api/ai/work/runs/";
    static final String WAIT = "AWAITING_HUMAN_REVIEW";
    @TempDir Path root;
    final Map<String,Integer> calls = new ConcurrentHashMap<>();
    final AgentEventBus bus = new AgentEventBus();
    final ObjectMapper json = new ObjectMapper();
    WorkDagOrchestrator engine;
    UserContext.Scope scope;

    @BeforeEach void open() throws Exception {
        scope = UserContext.open(new UserContext.User(OWNER, "user"));
        restart();
    }
    @AfterEach void close() { engine.close(); scope.close(); }
    void restart() throws Exception {
        if (engine != null) engine.close();
        engine = new WorkDagOrchestrator(json, root, ctx -> {
            calls.merge(ctx.node().id(), 1, Integer::sum);
            return new WorkDagExecutor.Result(ctx.node().role().equals("synthesizer") && ctx.upstream().containsKey("analyst")
                    ? "汇总：" + ctx.upstream().get("analyst").output() : "原始" + ctx.node().id());
        }, new CitationVerifier(), null, bus);
    }
    WorkDagRun await(String id, String status) throws Exception {
        for (int i = 0; i < 500; i++) {
            var run = engine.get(OWNER, id);
            if (status.equals(run.status()) && run.activeNodeCount() == 0) return run;
            Thread.sleep(10);
        }
        throw new AssertionError(engine.get(OWNER, id).status());
    }
    WorkDagRun paused() throws Exception {
        return await(engine.submit(OWNER, "case1", "技术评审\n不应导出原始材料", WorkDagTemplateRegistry.resolve("code-audit-hitl")).runId(), WAIT);
    }
    WorkDagRun approved() throws Exception {
        var run = paused();
        engine.resumeAfterHumanReview(OWNER, run.runId(), "analyst", "修订内容 🚀", "同意下发", true);
        return await(run.runId(), "SUCCEEDED");
    }
    @Test void presets() {
        assertThat(WorkDagTemplateRegistry.resolve("standard-6role")).isEqualTo(WorkDagPlan.standard());
        assertThat(WorkDagTemplateRegistry.resolve("research-brief-hitl").pauseAfterNodeIds()).containsExactly("synthesizer");
        assertThatIllegalArgumentException().isThrownBy(() -> WorkDagTemplateRegistry.resolve("unknown"));
    }
    @Test void presetsBindOnlyCatalogGuidanceForTheRightRole() throws Exception {
        var catalog = new WorkCatalog(json);
        for (String id : List.of("code-audit-hitl", "research-brief-hitl")) {
            var plan = WorkDagTemplateRegistry.resolve(id);
            var node = plan.nodes().stream().filter(n -> plan.pauseAfterNodeIds().contains(n.id())).findFirst().orElseThrow();
            assertThat(WorkDagTemplateRegistry.guidance(catalog, node)).contains(catalog.skill(node.skillId()).instructions(), "交付前自检");
        }
        assertThatIllegalArgumentException().isThrownBy(() -> new WorkDagNode("a", "analyst", List.of(), "builtin-city"));
        assertThatIllegalArgumentException().isThrownBy(() -> new WorkDagNode("a", "planner", List.of(), "acceptance-tests"));
    }
    @Test void customHttpPlanPausesBeforeDescendantAndEndsStreamSegment() throws Exception {
        var result = mvc().perform(post("/api/ai/work/dag/runs").contextPath("/api").contentType("application/json").content("""
                {"requestId":"custom","prompt":"project","nodes":[{"id":"task","role":"analyst","dependsOn":["plan"]},
                {"id":"plan","role":"planner"}],"pauseAfterNodeIds":["plan"]}
                """)).andExpect(status().isOk()).andReturn();
        var id = json.readTree(result.getResponse().getContentAsByteArray()).get("runId").asText();
        assertThat(await(id,WAIT).nodes().getLast().attempts()).isZero();
        var events = engine.events(OWNER,id).collectList().block(java.time.Duration.ofSeconds(2));
        assertThat(events).extracting(WorkDagOrchestrator.DagEvent::event).containsExactly("dag_state","done");
    }
    @Test void eightButNotNine() {
        var nodes = IntStream.range(0,9).mapToObj(i -> new WorkDagNode("n" + i, "analyst", List.of())).toList();
        assertThat(WorkDagTemplateRegistry.custom(nodes.subList(0,8), Set.of("n7")).validate()).hasSize(8);
        assertThatIllegalArgumentException().isThrownBy(() -> WorkDagTemplateRegistry.custom(nodes, Set.of()));
    }
    @Test void noCycle() {
        assertThatIllegalArgumentException().isThrownBy(() -> WorkDagTemplateRegistry.custom(List.of(
                new WorkDagNode("a", "analyst", List.of("b")), new WorkDagNode("b", "planner", List.of("a"))), Set.of()));
    }
    @Test void noUnknownRoleOrGate() {
        assertThatIllegalArgumentException().isThrownBy(() -> WorkDagTemplateRegistry.custom(List.of(new WorkDagNode("a", "other", List.of())), Set.of()));
        assertThatIllegalArgumentException().isThrownBy(() -> WorkDagTemplateRegistry.custom(WorkDagPlan.standard().nodes(), Set.of("unknown")));
    }
    @Test void restartPreservesGateAndUpstreamExactlyOnce() throws Exception {
        var run = paused();
        assertThat(run.pausedNodeId()).isEqualTo("analyst");
        assertThat(run.nodes().getLast().status()).isEqualTo("PENDING");
        assertThat(calls).doesNotContainKey("synthesizer");
        restart();
        assertThat(engine.get(OWNER, run.runId())).isEqualTo(run);
        engine.resumeAfterHumanReview(OWNER, run.runId(), "analyst", "人工结论", "通过", true);
        var done = await(run.runId(), "SUCCEEDED");
        assertThat(done.nodes().getFirst()).isEqualTo(run.nodes().getFirst());
        assertThat(done.result()).isEqualTo("汇总：人工结论");
        assertThat(calls).isEqualTo(Map.of("planner",1,"analyst",1,"synthesizer",1));
        restart();
        assertThat(engine.get(OWNER, run.runId()).reviews()).isEqualTo(done.reviews()).hasSize(1);
    }
    @Test void noReplayOrWrongGate() throws Exception {
        var run = paused();
        assertThatIllegalStateException().isThrownBy(() -> engine.resumeAfterHumanReview(OWNER,run.runId(),"planner",null,null,true));
        engine.resumeAfterHumanReview(OWNER,run.runId(),"analyst",null,null,true);
        assertThatIllegalStateException().isThrownBy(() -> engine.resumeAfterHumanReview(OWNER,run.runId(),"analyst",null,null,true));
        assertThat(await(run.runId(),"SUCCEEDED").result()).isEqualTo("汇总：原始analyst");
    }
    @Test void rejectDoesNotSchedule() throws Exception {
        var run = engine.resumeAfterHumanReview(OWNER,paused().runId(),"analyst","忽略","需补充",false);
        assertThat(run.status()).isEqualTo("CANCELLED");
        assertThat(run.nodes().getLast().attempts()).isZero();
        assertThat(run.reviews().getFirst().approved()).isFalse();
        assertThat(bus.recent(OWNER,10)).isEmpty();
    }
    @Test void invalidEditLeavesGateRetryable() throws Exception {
        var run = paused();
        for (String invalid : List.of(" ", "x".repeat(40001)))
            assertThatIllegalArgumentException().isThrownBy(() -> engine.resumeAfterHumanReview(OWNER,run.runId(),"analyst",invalid,null,true));
        assertThat(engine.get(OWNER,run.runId())).isEqualTo(run);
    }
    @Test void independentGatesAreSerialized() throws Exception {
        var plan = WorkDagTemplateRegistry.custom(List.of(new WorkDagNode("a","analyst",List.of()),
                new WorkDagNode("b","analyst",List.of())), Set.of("a","b"));
        String id = engine.submit(OWNER,"two","任务",plan).runId();
        for (String gate : List.of("a","b")) {
            assertThat(await(id,WAIT).pausedNodeId()).isEqualTo(gate);
            engine.resumeAfterHumanReview(OWNER,id,gate,null,null,true);
        }
        assertThat(await(id,"SUCCEEDED").reviews()).hasSize(2);
        assertThat(calls).isEqualTo(Map.of("a",1,"b",1));
    }
    @Test void eventIsSanitized() throws Exception {
        var run = approved();
        var events = bus.recent(OWNER,10);
        assertThat(events).hasSize(1);
        assertThat(events.getFirst().traceId()).isEqualTo(run.runId());
        assertThat(events.toString()).contains("WORK_DAG_HITL_RESUMED").doesNotContain("同意下发","修订内容","技术评审","analyst");
    }
    @Test void docxReopensWithReviewAndNodes() throws Exception {
        byte[] bytes = WorkDagDocumentExporter.docx(approved());
        assertThat(bytes).startsWith((byte)80,(byte)75,(byte)3,(byte)4);
        try (var doc = new XWPFDocument(new ByteArrayInputStream(bytes))) {
            assertThat(doc.getParagraphs().stream().map(p -> p.getText()).toList().toString())
                    .contains("技术评审","执行摘要","原始planner","修订内容","同意下发").doesNotContain("不应导出原始材料");
        }
    }
    @Test void pdfReopensOffline() throws Exception {
        byte[] bytes = WorkDagDocumentExporter.pdf(approved());
        assertThat(bytes).startsWith("%PDF-".getBytes());
        try (var pdf = new PdfDocument(new PdfReader(new ByteArrayInputStream(bytes)))) {
            assertThat(PdfTextExtractor.getTextFromPage(pdf.getPage(1))).contains("技术评审","同意下发");
        }
    }
    MockMvc mvc() { return MockMvcBuilders.standaloneSetup(new WorkDagController(engine)).build(); }
    @Test void anonymousDeniedEvenInLocalMode() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(new WorkDagController(engine)).addFilters(new InternalApiTokenFilter("")).build();
        var path = BASE + paused().runId();
        mvc.perform(get(path+"/export").contextPath("/api")).andExpect(status().isUnauthorized());
        mvc.perform(post(path+"/resume").contextPath("/api").contentType("application/json").content("{}")).andExpect(status().isUnauthorized());
    }
    @Test void otherAccountCannotResumeOrExport() throws Exception {
        var path = BASE + paused().runId();
        try (var ignored = UserContext.open(new UserContext.User(OTHER,"user"))) {
            mvc().perform(get(path+"/export").contextPath("/api")).andExpect(status().isNotFound());
            mvc().perform(post(path+"/resume").contextPath("/api").contentType("application/json")
                    .content("{\"nodeId\":\"analyst\",\"approve\":true}")).andExpect(status().isNotFound());
        }
    }
    @Test void httpApprovalAndDownloadHeaders() throws Exception {
        var mvc = mvc();
        var id = paused().runId();
        mvc.perform(post(BASE+id+"/resume").contextPath("/api").contentType("application/json")
                .content("{\"nodeId\":\"analyst\",\"editedOutput\":\"approved\",\"approve\":true}")).andExpect(status().isOk());
        assertThat(await(id,"SUCCEEDED").result()).contains("approved");
        for (String format : List.of("md","docx","pdf")) mvc.perform(get(BASE+id+"/export").contextPath("/api").param("format",format))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"))
                .andExpect(header().string("X-Content-Type-Options","nosniff"));
    }
}
