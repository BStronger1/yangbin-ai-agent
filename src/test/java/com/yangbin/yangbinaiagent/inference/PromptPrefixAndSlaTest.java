package com.yangbin.yangbinaiagent.inference;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.config.InternalApiTokenFilter;
import com.yangbin.yangbinaiagent.governance.ModelGovernance;
import com.yangbin.yangbinaiagent.governance.TaskTraceStore;
import com.yangbin.yangbinaiagent.inference.PromptPrefixPlanner.*;
import com.yangbin.yangbinaiagent.runtime.AgentEventBus;
import com.yangbin.yangbinaiagent.runtime.AgentRuntimeEvent.*;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class PromptPrefixAndSlaTest {
    private static final String A = "a".repeat(32), B = "b".repeat(32);
    private static final String TIME = "2026-12-16T09:55:43Z", ID = "2abeec54-526a-49ea-8b20-61875546cbd7";
    private final Clock clock = mock(Clock.class);
    private final PromptPrefixPlanner planner = new PromptPrefixPlanner(clock, 64, Duration.ofMinutes(5));
    private final AgentEventBus bus = new AgentEventBus();
    private final InferenceSlaService sla = new InferenceSlaService(planner, bus, 1500, 15000);
    private final Volatile tail = new Volatile(TIME, ID, "recent", "question", "evidence");
    private Plan plan(String owner, String model, String system) {
        return planner.plan(owner, model, new Stable(system, Map.of(), null, null), tail);
    }
    @Test void exactUtf8HashAndSeparation() {
        var result = plan(A, "m", "abc");
        assertThat(result.prefixHash()).isEqualTo("ba7816bf8f01cfea");
        assertThat(result.stablePrefix()).isEqualTo("abc");
        assertThat(result.volatileSuffix()).containsSubsequence(TIME, ID, "recent", "question", "evidence");
        assertThat(result.estimatedPrefixTokens()).isEqualTo(1);
        assertThat(result.estimatedSavedInputTokens()).isZero();
        assertThat(result.toString()).doesNotContain("abc", "question");
    }
    @Test void shuffledToolsAndChangingSuffixReusePrefix() {
        var tools = new LinkedHashMap<String,String>();
        tools.put("z", "{}"); tools.put("a", "{\"type\":\"string\"}");
        var first = planner.plan(A, "m", new Stable("指令", tools, "skills", "summary"), tail);
        var next = planner.plan(A, "m", new Stable("指令", tools.reversed(), "skills", "summary"),
                new Volatile("later", "other", "more", "changed", "new"));
        assertThat(first.stablePrefix()).containsSubsequence("指令", "tool:a", "tool:z", "skills", "summary");
        assertThat(next.prefixHash()).isEqualTo(first.prefixHash()).isEqualTo("8be558d5be4ab3b2");
        assertThat(next.prefixHit()).isTrue();
        assertThat(next.estimatedCachedTokens()).isPositive().isEqualTo(first.estimatedPrefixTokens());
        assertThat(next.estimatedSavedInputTokens()).isEqualTo(next.estimatedCachedTokens());
        assertThat(next.hitRate()).isEqualTo(.5);
        assertThat(next.prefixChurnCount()).isZero();
    }
    @Test void contentChangesChurnEvenWhenReturningToWarmPrefix() {
        plan(A,"m","first"); plan(A,"m","second");
        var result = plan(A,"m","first");
        assertThat(result.prefixHit()).isTrue();
        assertThat(result.prefixChurnCount()).isEqualTo(2);
    }
    @Test void ttlExpiresExactlyFiveMinutesAfterLastUse() {
        when(clock.millis()).thenReturn(0L, 299999L, 599999L);
        assertThat(plan(A,"m","same").prefixHit()).isFalse();
        assertThat(plan(A,"m","same").prefixHit()).isTrue();
        assertThat(plan(A,"m","same").prefixHit()).isFalse();
    }
    @Test void lruEvictsColdEntryAcrossModels() {
        for(int i=0;i<64;i++) plan(A,"m","p"+i);
        plan(A,"m","p0"); plan(A,"n","extra");
        assertThat(plan(A,"m","p0").prefixHit()).isTrue();
        assertThat(plan(A,"m","p1").prefixHit()).isFalse();
        assertThat(planner.stats(A).retained()).isEqualTo(64);
    }
    @Test void noCrossAccountOrModelHits() {
        plan(A,"m","abc");
        assertThat(plan(B,"m","abc").prefixHit()).isFalse();
        assertThat(plan(A,"n","abc").prefixHit()).isFalse();
        assertThat(planner.stats(B).requests()).isOne();
        assertThat(planner.stats(A).prefixChurnCount()).isZero();
        assertThatIllegalArgumentException().isThrownBy(() -> plan("","m","abc"));
    }
    @Test void concurrentSameKeyHasExactlyOneColdPlan() {
        assertThat(IntStream.range(0,100).parallel().filter(i -> plan(A,"m","abc").prefixHit()).count()).isEqualTo(99);
    }
    @Test void diagnoseAndRejectDriftWithoutEchoingContent() {
        var warnings = planner.diagnosePrefixStability(TIME + " " + ID + " {\"z\":0,\"a\":1}");
        assertThat(warnings).hasSize(3);
        assertThat(warnings.toString()).contains("ISO_TIMESTAMP", "UUID", "JSON_KEY_ORDER").doesNotContain(TIME, ID);
        for (String bad : List.of(TIME, ID, A)) assertThatIllegalArgumentException().isThrownBy(() -> plan(A,"m",bad));
        assertThat(planner.stats(A).requests()).isZero();
    }
    @Test void diagnosisComparesOnlySiblings() {
        assertThat(planner.diagnosePrefixStability("{\"x\":{\"a\":1},\"y\":2}")).isEmpty();
        assertThat(planner.diagnosePrefixStability("{\"x\":{\"b\":1,\"a\":0}}")).hasSize(1);
    }
    private void sample(String owner, String task, String model, Long ttft, long e2e, boolean hit) {
        var trace = new TaskTraceStore.TraceRecord(UUID.randomUUID().toString(), null, owner, task, "SUCCEEDED",
                1, e2e, "fixture", model, null, null, ttft, null, null, "unknown", null, List.of());
        sla.record(trace, new InferenceSlaService.Observation(Workspace.CHAT, PromptPrefixPlanner.hash(model), hit));
    }
    private InferenceSlaService.Bucket bucket() { return sla.snapshot(A).buckets().getFirst(); }
    @Test void exactNearestRanks() {
        for (long i=20;i>0;i--) sample(A,"chat","m",i,i*3,i%2==0);
        assertThat(bucket().ttftP50Ms()).isEqualTo(10);
        assertThat(bucket().ttftP95Ms()).isEqualTo(19);
        assertThat(bucket().e2eP50Ms()).isEqualTo(30);
        assertThat(bucket().e2eP95Ms()).isEqualTo(57);
        assertThat(bucket().prefixCacheHitRate()).isEqualTo(.5);
    }
    @Test void oldestBreachAndHitRollOffAndMissingTtftIsNotZero() {
        sample(A,"chat","m",2000L,16000,true);
        for(int i=0;i<256;i++) sample(A,"chat","m",null,10,false);
        assertThat(bucket().sampleCount()).isEqualTo(256);
        assertThat(bucket().ttftP95Ms()).isNull();
        assertThat(bucket().slaBreachCount()).isZero();
        assertThat(bucket().prefixCacheHitRate()).isZero();
    }
    @Test void independentWorkspaceModelAndOwnerBuckets() {
        sample(A,"chat","m",1L,1,true); sample(A,"work","m",2L,2,false);
        sample(A,"work","n",3L,3,true); sample(B,"chat","m",4L,4,false);
        assertThat(sla.snapshot(A).buckets()).hasSize(3).allMatch(b -> b.sampleCount()==1);
        assertThat(sla.snapshot(B).buckets()).hasSize(1);
    }
    @Test void strictThresholdsOneRedactedEventPerBreachedRequest() {
        sample(A,"work","private",1500L,15000,false);
        sample(A,"work","private",1501L,15000,false);
        sample(A,"work","private",null,15001,false);
        sample(A,"work","private",1501L,15001,false);
        assertThat(bus.recent(A,10)).hasSize(3).allMatch(e -> e.eventType()==EventType.INFERENCE_SLA_BREACH);
        assertThat(bus.recent(A,1).getFirst().metrics()).containsOnlyKeys("ttftMs","durationMs");
        assertThat(bucket().slaBreachCount()).isEqualTo(3);
        assertThat(bus.recent(B,10)).isEmpty();
    }
    @Test void governedCallsReachTraceAndSlaWithoutNetwork(@TempDir Path dir) {
        var json = new ObjectMapper(); var realClock = Clock.systemUTC();
        var traces = new TaskTraceStore(json, dir, realClock); traces.setEventBus(bus);
        var ledger = new ModelGovernance(json,dir,realClock,new ModelGovernance.Limits(2,4,50,1000000,1024));
        ledger.setTraceStore(traces); ledger.setInferenceSla(sla);
        var model = ledger.govern(mock(ChatModel.class),"fixture","custom-secret");
        var system = SystemMessage.builder().text("stable").metadata(Map.of("inferenceWorkspace","work")).build();
        try(var ignored = UserContext.open(new UserContext.User(A,"user"))) {
            for(String text : List.of("one","two")) model.call(new Prompt(List.of(system,new UserMessage(text))));
        }
        assertThat(bus.recent(A,10)).filteredOn(e -> e.eventType()==EventType.TRACE_STORED).hasSize(2);
        assertThat(bucket().workspace()).isEqualTo(Workspace.WORK);
        assertThat(bucket().prefixCacheHitRate()).isEqualTo(.5);
    }
    @Test void delegateReceivesStableToolOrderWithoutMutatingCaller(@TempDir Path dir) {
        var ledger = new ModelGovernance(new ObjectMapper(),dir,Clock.systemUTC(),new ModelGovernance.Limits(2,4,50,1000000,1024));
        var callbacks = new ArrayList<ToolCallback>();
        for (String name : List.of("z", "a")) {
            var callback = mock(ToolCallback.class);
            when(callback.getToolDefinition()).thenReturn(ToolDefinition.builder().name(name).description(name).inputSchema("{}").build());
            callbacks.add(callback);
        }
        var options = ToolCallingChatOptions.builder().toolCallbacks(callbacks).internalToolExecutionEnabled(false).build();
        var prompt = new Prompt(List.of(new SystemMessage("rules"), new UserMessage("hello")), options);
        ChatModel delegate = actual -> {
            assertThat(((ToolCallingChatOptions)actual.getOptions()).getToolCallbacks()).containsExactlyElementsOf(callbacks.reversed());
            assertThat(actual.getInstructions()).containsExactlyElementsOf(prompt.getInstructions());
            return null;
        };
        try(var ignored = UserContext.open(new UserContext.User(A,"user"))) {
            ledger.govern(delegate,"fixture","m").call(prompt);
        }
        assertThat(options.getToolCallbacks().getFirst().getToolDefinition().name()).isEqualTo("z");
    }
    @Test void unauthenticatedHttp401() throws Exception {
        MockMvcBuilders.standaloneSetup(new InferenceController(sla)).build()
                .perform(get("/api/ai/inference/sla").contextPath("/api")).andExpect(status().isUnauthorized());
    }
    @Test void emptyProxyTokenNeverFallsBackToLocalAdmin() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(new InferenceController(sla))
                .addFilters(new InternalApiTokenFilter("")).build();
        for (String path : List.of("/api/ai/inference/sla", "/api/ai/inference;x=1/sla"))
            mvc.perform(get(path).contextPath("/api")).andExpect(status().isUnauthorized());
    }
    @Test void authenticatedResponseContainsNoIdentifiersOrPrompts() throws Exception {
        var plan = plan(A,"model-secret","sensitive-text");
        sample(A,"chat","model-secret",10L,20,true); sample(B,"work","other",9999L,98765,false);
        var mvc = MockMvcBuilders.standaloneSetup(new InferenceController(sla))
                .addFilters(new InternalApiTokenFilter("fixture")).build();
        mvc.perform(get("/ai/inference/sla")).andExpect(status().isUnauthorized());
        var result = mvc.perform(get("/ai/inference/sla").param("owner",B)
                        .header("X-Internal-Token","fixture").header("X-User-Id",A).header("X-User-Role","user"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store")).andReturn();
        assertThat(result.getResponse().getContentAsString()).contains("ttftP95Ms","prefixCacheHitRate")
                .doesNotContain(A,B,"model-secret","sensitive-text",plan.prefixHash(),"98765","WORK");
    }
}
