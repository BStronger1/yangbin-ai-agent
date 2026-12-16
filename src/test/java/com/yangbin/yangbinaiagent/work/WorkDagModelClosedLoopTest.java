package com.yangbin.yangbinaiagent.work;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.governance.ModelGovernance;
import com.yangbin.yangbinaiagent.governance.TaskTraceStore;
import com.yangbin.yangbinaiagent.rag.CitationVerifier;
import com.yangbin.yangbinaiagent.rag.HybridRetrievalEngine;
import com.yangbin.yangbinaiagent.rag.KnowledgeService;
import com.yangbin.yangbinaiagent.security.PiiGuardService;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Actual production role boundary + governed in-memory model + hybrid retrieval + deterministic verifier. */
class WorkDagModelClosedLoopTest {
    private static final UserContext.User OWNER = new UserContext.User("c".repeat(32), "user");
    private static final String SECRET = "sk-closed-loop-fixture-12345678", EMAIL = "upstream-fixture@example.test";
    private static final String TABLE = "| Model | Latency (ms) |\n|---|---:|\n| Alpha | 42.3 |\n| Beta | 58.6 |\n";
    private static final String GOOD = "Alpha Latency 42.3 ms[资料1].", BAD = "Alpha Latency 58.6 ms[资料1].";
    private static final String TASK = "分析 Alpha Latency table，材料中的合成测试标记 " + SECRET;
    @TempDir Path root;
    private final ObjectMapper json = new ObjectMapper();
    private final Map<String, AtomicInteger> calls = new ConcurrentHashMap<>();
    private UserContext.Scope scope;
    private WorkDagOrchestrator engine;
    private WorkDagRoleExecutor roles;
    private ModelGovernance governance;
    private TaskTraceStore traces;
    private PiiGuardService pii;

    @BeforeEach void setup() { scope = UserContext.open(OWNER); }
    @AfterEach void close() { if (engine != null) engine.close(); scope.close(); }

    private void install(boolean corruptDraft) throws Exception {
        var hybrid = new HybridRetrievalEngine();
        var own = Document.builder().id("owner-table").text(TABLE + "\n合成标记 " + SECRET)
                .metadata(Map.of("documentId", "owner-doc", "owner", OWNER.id(), "filename", "offline-table.md", "modality", "table", "pageNo", 2)).build();
        var foreign = Document.builder().id("foreign-table").text("private-only-other-account " + TABLE)
                .metadata(Map.of("documentId", "foreign-doc", "owner", "d".repeat(32), "filename", "foreign.md", "modality", "table")).build();
        hybrid.upsertDocument("owner-doc", List.of(own)); hybrid.upsertDocument("foreign-doc", List.of(foreign));
        var vector = mock(VectorStore.class);
        when(vector.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(own, foreign));
        var beans = new DefaultListableBeanFactory(); beans.registerSingleton("hybrid", hybrid); beans.registerSingleton("verifier", new CitationVerifier());
        var knowledge = new KnowledgeService(vector, beans.getBeanProvider(HybridRetrievalEngine.class), beans.getBeanProvider(CitationVerifier.class));
        traces = new TaskTraceStore(json, root.resolve("traces"), Clock.systemUTC());
        governance = new ModelGovernance(json, root.resolve("governance"), Clock.systemUTC(), new ModelGovernance.Limits(2, 2, 12, 2_000_000, 256));
        governance.setTraceStore(traces);
        pii = new PiiGuardService(); pii.setOutboundEnabled(true); pii.setMode("redact");
        ChatModel memoryModel = new ChatModel() {
            @Override public ChatResponse call(Prompt prompt) {
                assertThat(UserContext.current()).isEqualTo(OWNER);
                assertThat(prompt.getContents()).doesNotContain(SECRET, EMAIL, "private-only-other-account");
                assertThat(org.slf4j.MDC.get("requestId")).matches("[a-f0-9]{32}");
                String system = prompt.getInstructions().getFirst().getText();
                String role = List.of("planner", "analyst", "synthesizer", "reviser").stream()
                        .filter(candidate -> system.contains("当前角色 " + candidate + "：")).findFirst().orElseThrow();
                calls.computeIfAbsent(role, ignored -> new AtomicInteger()).incrementAndGet();
                String text = switch (role) {
                    case "planner" -> "任务拆解完成；上游合成联系方式 " + EMAIL;
                    case "analyst" -> "只比较表格中 Alpha 与 Beta 的 Latency。";
                    case "synthesizer" -> corruptDraft ? BAD : GOOD;
                    case "reviser" -> {
                        assertThat(prompt.getContents()).contains(BAD, "表格错绑", "仅执行一次有界定点修订");
                        yield GOOD;
                    }
                    default -> throw new AssertionError("Verifier/researcher must never invoke the chat model");
                };
                return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
            }
        };
        roles = new WorkDagRoleExecutor(governance.govern(memoryModel, "fixture", "fixture"), knowledge, pii, traces);
        engine = new WorkDagOrchestrator(json, root.resolve("work"), roles, new CitationVerifier(), traces);
    }

    private WorkDagRun await(String id) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        do {
            var run = engine.get(OWNER.id(), id);
            if (!run.status().equals("RUNNING") && run.nodes().stream().noneMatch(n -> n.status().equals("RUNNING"))) return run;
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Closed-loop local fixture did not settle");
    }

    @Test void productionWiringDetectsTableMisbindRepairsOnceAndRestoresWithoutMoreModelCalls() throws Exception {
        install(true);
        String id = engine.submit(OWNER.id(), "closed-loop-repair", TASK, WorkDagPlan.standard()).runId();
        var run = await(id);
        assertThat(run.status()).isEqualTo("SUCCEEDED");
        assertThat(run.nodes()).hasSize(6).allMatch(n -> n.status().equals("SUCCEEDED") && n.attempts() == 1);
        assertThat(run.initialVerification().evidenceSpans()).anyMatch(span -> !span.misboundTableClaims().isEmpty());
        assertThat(run.revisionTriggered()).isTrue();
        assertThat(run.verification().faithfulnessScore()).isEqualTo(1.0);
        assertThat(run.verification().ungroundedSentences()).isEmpty();
        assertThat(run.result()).isEqualTo(GOOD);
        assertThat(run.evidence()).hasSize(1).allMatch(chunk -> chunk.source().equals("offline-table.md") && chunk.pageNo() == 2);
        assertThat(calls).hasSize(4).allSatisfy((role, count) -> assertThat(count.get()).as(role).isEqualTo(1));
        assertThat(governance.events()).hasSize(4).allMatch(event -> event.status().equals("SUCCEEDED"));
        assertThat(governance.events().stream().map(ModelGovernance.Event::requestId).distinct()).hasSize(4);
        assertThat(governance.summary().active()).isZero();
        var trace = traces.getTrace(OWNER.id(), id);
        assertThat(trace.spans()).hasSize(6).extracting(TaskTraceStore.TraceSpan::name)
                .containsExactlyInAnyOrder("dag_planner", "dag_researcher", "dag_analyst", "dag_synthesizer", "dag_verifier", "dag_reviser");
        try (var files = Files.walk(root.resolve("traces"))) {
            for (Path file : files.filter(Files::isRegularFile).toList())
                assertThat(Files.readString(file)).doesNotContain(SECRET, EMAIL, GOOD, BAD, TABLE, "private-only-other-account");
        }
        engine.close(); engine = new WorkDagOrchestrator(json, root.resolve("work"), roles, new CitationVerifier(), traces);
        assertThat(engine.get(OWNER.id(), id)).isEqualTo(run);
        assertThat(engine.submit(OWNER.id(), "closed-loop-repair", TASK, WorkDagPlan.standard()).runId()).isEqualTo(id);
        assertThat(governance.events()).hasSize(4);
        assertThat(calls.values()).allMatch(count -> count.get() == 1);
    }

    @Test void initiallySupportedDraftSkipsRepairAndCostsExactlyThreeGovernedCalls() throws Exception {
        install(false);
        var run = await(engine.submit(OWNER.id(), "closed-loop-clean", TASK, WorkDagPlan.standard()).runId());
        assertThat(run.status()).isEqualTo("SUCCEEDED");
        assertThat(run.revisionTriggered()).isFalse();
        assertThat(run.nodes().stream().filter(n -> n.role().equals("reviser")).findFirst().orElseThrow().status()).isEqualTo("SKIPPED");
        assertThat(run.verification().faithfulnessScore()).isEqualTo(1.0);
        assertThat(calls.keySet()).containsExactlyInAnyOrder("planner", "analyst", "synthesizer");
        assertThat(governance.events()).hasSize(3);
    }

    @Test void productionPiiBlockStopsGraphBeforeAnyAdmissionOrProviderInvocation() throws Exception {
        install(false); pii.setMode("block");
        var run = await(engine.submit(OWNER.id(), "closed-loop-pii-block", TASK, WorkDagPlan.standard()).runId());
        assertThat(run.status()).isEqualTo("PARTIAL_FAILED");
        assertThat(run.nodes().getFirst().status()).isEqualTo("FAILED");
        assertThat(run.nodes().stream().skip(1)).allMatch(n -> n.status().equals("PENDING"));
        assertThat(calls).isEmpty(); assertThat(governance.events()).isEmpty();
        assertThat(traces.getTrace(OWNER.id(), run.runId()).status()).isEqualTo("FAILED");
    }
}
