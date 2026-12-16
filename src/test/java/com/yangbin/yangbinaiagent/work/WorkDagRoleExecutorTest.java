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
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class WorkDagRoleExecutorTest {
    private static final UserContext.User A = new UserContext.User("a".repeat(32), "user");
    private static final String SECRET = "sk-offline-fixture-12345678", EMAIL = "dag-fixture@example.test", PHONE = "13800138000";
    @TempDir Path root;
    private final ObjectMapper json = new ObjectMapper();
    private UserContext.Scope scope;
    private ChatModel upstream;
    private ModelGovernance governance;
    private PiiGuardService guard;
    private TaskTraceStore traces;
    private WorkDagRoleExecutor executor;

    @BeforeEach void setup() {
        scope = UserContext.open(A);
        upstream = mock(ChatModel.class);
        when(upstream.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(new Generation(new AssistantMessage("本地确定性角色结果")))));
        governance = new ModelGovernance(json, root.resolve("governance"), Clock.systemUTC(), new ModelGovernance.Limits(2, 2, 20, 2_000_000, 128));
        traces = new TaskTraceStore(json, root.resolve("traces"), Clock.systemUTC());
        governance.setTraceStore(traces);
        guard = new PiiGuardService();
        executor = new WorkDagRoleExecutor(governance.govern(upstream, "fixture", "fixture"), (KnowledgeService) null, guard, traces);
    }
    @AfterEach void close() { scope.close(); org.slf4j.MDC.clear(); }

    private WorkDagExecutor.Context context(String role, String prompt) {
        return new WorkDagExecutor.Context(A.id(), UUID.randomUUID().toString(), prompt,
                new WorkDagNode(role, role, List.of()), Map.of(), List.of(), null, null);
    }
    private WorkDagExecutor.Result execute(WorkDagExecutor.Context context) throws Exception {
        try (var ignored = org.slf4j.MDC.putCloseable("requestId", UUID.randomUUID().toString().replace("-", ""))) {
            return executor.execute(context);
        }
    }

    @Test void everyModelRoleUsesOneExistingGovernanceAdmissionAndNoImplicitRetry() throws Exception {
        for (String role : List.of("planner", "analyst", "synthesizer", "reviser")) {
            var input = context(role, "汇总材料");
            if (role.equals("reviser")) input = new WorkDagExecutor.Context(input.ownerId(), input.runId(), input.prompt(), input.node(),
                    input.upstream(), input.evidence(), new CitationVerifier.Report(List.of(), List.of("待修正句"), 0, 1, 0, List.of()), "草稿");
            assertThat(execute(input).output()).isEqualTo("本地确定性角色结果");
        }
        verify(upstream, times(4)).call(any(Prompt.class));
        assertThat(governance.events()).hasSize(4).allMatch(event -> event.status().equals("SUCCEEDED"));
        assertThat(governance.events().stream().map(ModelGovernance.Event::requestId).distinct().count()).isEqualTo(4);
        assertThat(governance.summary().active()).isZero();
    }

    @Test void assembledPromptGateRedactsTaskUpstreamEvidenceDraftAndVerifierFindings() throws Exception {
        guard.setOutboundEnabled(true); guard.setMode("redact");
        var report = new CitationVerifier.Report(List.of(EMAIL), List.of(SECRET), 0, 1, 0,
                List.of(new CitationVerifier.EvidenceSpan(PHONE, List.of("1"), 0, false, 0, 11, List.of(EMAIL), List.of(SECRET))));
        var input = new WorkDagExecutor.Context(A.id(), UUID.randomUUID().toString(), "用户 " + SECRET,
                new WorkDagNode("reviser", "reviser", List.of()), Map.of("previous", new WorkDagExecutor.Result("上游 " + EMAIL)),
                List.of(new CitationVerifier.EvidenceChunk("1", EMAIL, "证据 " + PHONE)), report, "草稿 " + SECRET);
        execute(input);
        var capture = org.mockito.ArgumentCaptor.forClass(Prompt.class); verify(upstream).call(capture.capture());
        assertThat(capture.getValue().getContents()).contains("[REDACTED]", "仅执行一次有界定点修订")
                .doesNotContain(SECRET, EMAIL, PHONE);
        try (var files = Files.walk(root.resolve("traces"))) {
            for (Path file : files.filter(Files::isRegularFile).toList())
                assertThat(Files.readString(file)).doesNotContain(SECRET, EMAIL, PHONE, "上游", "草稿");
        }
    }

    @Test void blockRejectsSensitiveUpstreamBeforeAdmissionAndProviderCall() {
        guard.setOutboundEnabled(true); guard.setMode("block");
        var input = new WorkDagExecutor.Context(A.id(), UUID.randomUUID().toString(), "普通任务",
                new WorkDagNode("synthesizer", "synthesizer", List.of()), Map.of("analysis", new WorkDagExecutor.Result(SECRET)),
                List.of(), null, null);
        assertThatThrownBy(() -> execute(input)).isInstanceOf(PiiGuardService.BlockedException.class).hasMessage(PiiGuardService.BLOCKED_MESSAGE);
        verify(upstream, never()).call(any(Prompt.class));
        assertThat(governance.events()).isEmpty();
        assertThat(traces.listTraces(A.id(), "FAILED", 10)).hasSize(1);
    }

    @Test void outboundDefaultRemainsDisabledAndAuditPreservesText() throws Exception {
        guard.setMode("block"); execute(context("planner", SECRET));
        guard.setOutboundEnabled(true); guard.setMode("audit"); execute(context("analyst", EMAIL));
        var capture = org.mockito.ArgumentCaptor.forClass(Prompt.class); verify(upstream, times(2)).call(capture.capture());
        assertThat(capture.getAllValues().getFirst().getContents()).contains(SECRET);
        assertThat(capture.getAllValues().getLast().getContents()).contains(EMAIL);
    }

    @Test void budgetDenialPreventsProviderAndDoesNotBecomeASecondModelAttempt() throws Exception {
        var single = new ModelGovernance(json, root.resolve("single"), Clock.systemUTC(), new ModelGovernance.Limits(2, 2, 1, 200_000, 128));
        executor = new WorkDagRoleExecutor(single.govern(upstream, "fixture", "fixture"), (KnowledgeService) null, guard, traces);
        execute(context("planner", "正常任务"));
        assertThatThrownBy(() -> execute(context("analyst", "后续任务"))).isInstanceOf(ModelGovernance.Denied.class);
        verify(upstream, times(1)).call(any(Prompt.class));
        assertThat(single.events()).hasSize(1);
    }

    @Test void researchReusesRealHybridIndexWithOwnerIsolationAndNoChatCall() throws Exception {
        var engine = new HybridRetrievalEngine();
        var own = Document.builder().id("own").text("latency benchmark Alpha 20 ms").metadata(Map.of("documentId", "own", "owner", A.id(), "filename", "own.md", "modality", "table", "pageNo", 3)).build();
        var other = Document.builder().id("other").text("latency benchmark private beta secret").metadata(Map.of("documentId", "other", "owner", "b".repeat(32), "filename", "private.md")).build();
        var shared = Document.builder().id("public").text("latency benchmark public baseline").metadata(Map.of("documentId", "public", "owner", "public", "filename", "public.md")).build();
        engine.upsertDocument("own", List.of(own)); engine.upsertDocument("other", List.of(other)); engine.upsertDocument("public", List.of(shared));
        var store = mock(VectorStore.class); when(store.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(own, other, shared));
        var beans = new DefaultListableBeanFactory(); beans.registerSingleton("engine", engine); beans.registerSingleton("verifier", new CitationVerifier());
        var knowledge = new KnowledgeService(store, beans.getBeanProvider(HybridRetrievalEngine.class), beans.getBeanProvider(CitationVerifier.class));
        executor = new WorkDagRoleExecutor(governance.govern(upstream, "fixture", "fixture"), knowledge, guard, traces);
        var result = execute(context("researcher", "latency benchmark"));
        assertThat(result.evidence()).hasSize(2).extracting(CitationVerifier.EvidenceChunk::source).containsExactlyInAnyOrder("own.md", "public.md");
        assertThat(result.output()).contains("[资料1]", "[资料2]").doesNotContain("private", "beta");
        assertThat(result.evidence().stream().filter(e -> e.source().equals("own.md")).findFirst().orElseThrow().pageNo()).isEqualTo(3);
        var search = org.mockito.ArgumentCaptor.forClass(SearchRequest.class); verify(store).similaritySearch(search.capture());
        assertThat(search.getValue().getFilterExpression().toString()).contains(A.id(), "public").doesNotContain("b".repeat(32));
        verify(upstream, never()).call(any(Prompt.class)); assertThat(governance.events()).isEmpty();
    }

    @Test void researcherWithoutKnowledgeIsExplicitAndVerifierNeverDelegatesToModel() throws Exception {
        assertThat(execute(context("researcher", "正常任务")).output()).contains("知识库未启用");
        assertThatThrownBy(() -> execute(context("verifier", "正常任务"))).isInstanceOf(IllegalArgumentException.class);
        verify(upstream, never()).call(any(Prompt.class));
    }

    @Test void callerCannotSubstituteOwnerAndProviderFailuresAreNeverRetried() throws Exception {
        var input = context("planner", "任务");
        var foreign = new WorkDagExecutor.Context("b".repeat(32), input.runId(), input.prompt(), input.node(), input.upstream(), input.evidence(), null, null);
        assertThatThrownBy(() -> execute(foreign)).isInstanceOf(IllegalArgumentException.class);
        verify(upstream, never()).call(any(Prompt.class));
        when(upstream.call(any(Prompt.class))).thenThrow(new IllegalStateException("provider-sensitive-content"));
        assertThatThrownBy(() -> execute(input)).isInstanceOf(IllegalStateException.class).hasMessageNotContaining("provider-sensitive-content");
        verify(upstream, times(1)).call(any(Prompt.class));
        assertThat(governance.events()).hasSize(1).allMatch(event -> event.status().equals("FAILED"));
    }
}
