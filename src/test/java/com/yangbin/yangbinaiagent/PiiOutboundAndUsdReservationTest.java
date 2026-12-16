package com.yangbin.yangbinaiagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.agent.YangbinManus;
import com.yangbin.yangbinaiagent.evaluation.ExecutionProvenance;
import com.yangbin.yangbinaiagent.governance.TaskTraceStore;
import com.yangbin.yangbinaiagent.router.SmartRouterService;
import com.yangbin.yangbinaiagent.security.*;
import com.yangbin.yangbinaiagent.work.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import java.nio.file.*;
import java.time.Clock;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class PiiOutboundAndUsdReservationTest extends ModelGovernanceUsdReservationContract {
    @TempDir Path piiDir;
    private final ObjectMapper json=new ObjectMapper();
    private final UserContext.User piiUser=new UserContext.User("a".repeat(32),"user");
    private static final String SECRET="sk-synthetic-only-12345678", EMAIL="fixture@example.test", PHONE="13800138000";
    private UserContext.Scope scope;
    private PiiGuardService guard;
    private ChatModel model;
    private PartnerChatService chat;
    private TaskTraceStore traces;
    private PartnerResources resources;
    @BeforeEach void piiSetup()throws Exception {
        scope=UserContext.open(piiUser);guard=new PiiGuardService();guard.setOutboundEnabled(true);
        model=mock(ChatModel.class);when(model.call(any(Prompt.class))).thenReturn(answer("安全回复"));
        var catalog=new WorkCatalog(json);var provenance=new ExecutionProvenance("wave2-fixture","test","fixture","");
        var work=new WorkService(json,model,catalog,provenance,piiDir.resolve("work").toString());
        resources=new PartnerResources(json,catalog,piiDir.resolve("work").toString());
        chat=new PartnerChatService(json,model,catalog,work,provenance,piiDir.resolve("work").toString(),resources);
        chat.setPiiGuard(guard);traces=new TaskTraceStore(json,piiDir.resolve("traces"),Clock.systemUTC());chat.setTraceStore(traces);
    }
    @AfterEach void piiClose(){chat.close();scope.close();}
    private static ChatResponse answer(String text){return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));}
    private static PartnerChatService.Input input(String conversation,int revision,String text){return new PartnerChatService.Input(conversation,UUID.randomUUID().toString(),revision,text,"auto",List.of(),null,"chat",null,false);}
    private PartnerChatService.Turn send(String text)throws Exception{return chat.send("office",input(UUID.randomUUID().toString(),0,text)).turns().getLast();}
    private String capturedText(){var capture=org.mockito.ArgumentCaptor.forClass(Prompt.class);verify(model).call(capture.capture());return capture.getValue().getInstructions().stream().map(Message::getText).reduce("",(a,b)->a+"\n"+b);}

    @Test void outboundDefaultDisabledAndOffPreserveCompatibility()throws Exception {
        var disabled=new PiiGuardService();disabled.setMode("block");assertThat(disabled.inspectOutbound(SECRET).action()).isEqualTo("pass");
        guard.setMode("off");var turn=send(SECRET+" "+EMAIL);assertThat(turn.piiGuardSummary().action()).isEqualTo("pass");assertThat(capturedText()).contains(SECRET,EMAIL);
    }
    @Test void allSensitiveFamiliesAreRedactedAndFindingsContainNoSamples()throws Exception {
        guard.setMode("redact");var samples=List.of(SECRET,PHONE,"11010519491231002X","4111111111111111",EMAIL,"Bearer synthetic-token","-----BEGIN PRIVATE KEY-----\nsynthetic\n-----END PRIVATE KEY-----");
        var result=guard.inspectOutbound(String.join(" ",samples));assertThat(result.action()).isEqualTo("redacted");assertThat(result.redactedCount()).isEqualTo(samples.size());
        for(var sample:samples)assertThat(result.sanitizedText()).doesNotContain(sample);
        assertThat(json.writeValueAsString(result.findings())).doesNotContain(SECRET,EMAIL,PHONE,"synthetic-token");
    }
    @Test void overlappingSecretMatchesCountOneReplacementAndLargeHistoryIsNotTruncated(){
        guard.setMode("redact");var result=guard.inspectOutbound("x".repeat(40000)+" Bearer "+SECRET);assertThat(result.redactedCount()).isEqualTo(1);assertThat(result.sanitizedText()).endsWith(" [REDACTED]");
    }
    @Test void blockExceptionCarriesOnlySanitizedContent(){
        guard.setMode("block");var blocked=catchThrowableOfType(()->guard.inspectOutbound("key "+SECRET),PiiGuardService.BlockedException.class);
        assertThat(blocked).hasMessage(PiiGuardService.BLOCKED_MESSAGE);assertThat(blocked.result().action()).isEqualTo("blocked");assertThat(blocked.result().sanitizedText()).isEqualTo("key [REDACTED]");
    }
    @Test void chatRedactsBeforeRoutingAndPersistenceAndKeepsSummary()throws Exception {
        guard.setMode("redact");var router=mock(SmartRouterService.class);chat.setSmartRouter(router);
        when(router.isEnabled()).thenReturn(true);
        when(router.route(anyString(),anyString(),isNull(),same(model))).thenAnswer(call->{assertThat((String)call.getArgument(0)).doesNotContain(SECRET,PHONE,EMAIL);return new SmartRouterService.RouteOutcome(model,null,null);});
        var turn=send(SECRET+" "+PHONE+" "+EMAIL);assertThat(turn.status()).isEqualTo("SUCCEEDED");assertThat(capturedText()).doesNotContain(SECRET,PHONE,EMAIL);
        assertThat(turn.piiGuardSummary().action()).isEqualTo("redacted");assertThat(turn.piiGuardSummary().redactedCount()).isEqualTo(3);
        try(var files=Files.walk(piiDir.resolve("work"))){for(var file:files.filter(Files::isRegularFile).filter(p->p.toString().endsWith(".json")).toList())assertThat(Files.readString(file)).doesNotContain(SECRET,PHONE,EMAIL);}
        assertThat(json.readValue(json.writeValueAsString(turn),PartnerChatService.Turn.class).piiGuardSummary()).isEqualTo(turn.piiGuardSummary());
    }
    @Test void blockStopsBothRouterAndModelWithoutWritingOriginal()throws Exception {
        guard.setMode("block");var router=mock(SmartRouterService.class);chat.setSmartRouter(router);
        var turn=send(SECRET+" "+EMAIL);assertThat(turn.status()).isEqualTo("FAILED");assertThat(turn.error()).isEqualTo(PiiGuardService.BLOCKED_MESSAGE);assertThat(turn.piiGuardSummary().action()).isEqualTo("blocked");
        verifyNoInteractions(router);verify(model,never()).call(any(Prompt.class));
        var records=traces.listTraces(piiUser.id(),"FAILED",10);assertThat(records).hasSize(1);
        assertThat(records.getFirst().spans()).extracting(TaskTraceStore.TraceSpan::kind).containsExactly("pii_guard");
        assertThat(records.getFirst().inputTokens()).isNull();assertThat(records.getFirst().outputTokens()).isNull();
        try(var files=Files.walk(piiDir.resolve("work"))){for(var file:files.filter(Files::isRegularFile).toList())assertThat(Files.readString(file)).doesNotContain(SECRET,EMAIL);}
    }
    @Test void auditAllowsCallAndPersistsOnlyClosedMetadataInPiiSpan()throws Exception {
        guard.setMode("audit");String request="c".repeat(32);
        try(var trace=org.slf4j.MDC.putCloseable("requestId",request)){var turn=send(EMAIL);assertThat(turn.piiGuardSummary().action()).isEqualTo("audit_flagged");assertThat(turn.piiGuardSummary().redactedCount()).isZero();}
        assertThat(capturedText()).contains(EMAIL);
        var trace=traces.completeTaskTrace(piiUser.id(),request,"SUCCEEDED");var span=trace.spans().stream().filter(s->s.kind().equals("pii_guard")).findFirst().orElseThrow();
        assertThat(span.meta()).containsEntry("action","audit_flagged").containsEntry("categories",List.of("email")).containsEntry("redactedCount",0L);
        assertThat(Files.readString(piiDir.resolve("traces").resolve(piiUser.id()).resolve("traces.jsonl"))).doesNotContain(EMAIL,SECRET);
    }
    @Test void traceWhitelistDropsHostileCategoriesAndFreeText(){
        traces.recordSpan(piiUser.id(),"c".repeat(32),"pii_guard",SECRET,"SUCCEEDED",0,Map.of("action","audit_flagged","categories",List.of("email",SECRET),"redactedCount",2,"text",EMAIL));
        var result=traces.completeTaskTrace(piiUser.id(),"c".repeat(32),"SUCCEEDED");assertThat(result.spans().getFirst().meta()).containsEntry("categories",List.of("email")).doesNotContainKey("text");
    }
    @Test void systemPreferencesAndPriorHistoryAreInspectedWhenFlagIsEnabledLater()throws Exception {
        guard.setOutboundEnabled(false);String id=UUID.randomUUID().toString();chat.send("office",input(id,0,EMAIL));
        chat.saveProfile("office",new PartnerChatService.Profile(0,PHONE));clearInvocations(model);guard.setOutboundEnabled(true);guard.setMode("redact");
        var turn=chat.send("office",input(id,1,"继续处理")).turns().getLast();assertThat(capturedText()).doesNotContain(EMAIL,PHONE);assertThat(turn.systemInstructions()).doesNotContain(PHONE);assertThat(turn.piiGuardSummary().categories()).contains("email","china_mobile");
    }
    @Test void blockedPreferencePreventsModelAndRouter()throws Exception {
        chat.saveProfile("office",new PartnerChatService.Profile(0,SECRET));guard.setMode("block");var router=mock(SmartRouterService.class);chat.setSmartRouter(router);
        assertThat(send("正常消息").piiGuardSummary().action()).isEqualTo("blocked");verifyNoInteractions(router);verify(model,never()).call(any(Prompt.class));
    }
    @Test void extractedAttachmentTextIsRedactedBeforeModelAndTurnStorage()throws Exception {
        guard.setMode("redact");var resource=resources.importMcp("office",UUID.randomUUID().toString(),"attachment "+SECRET+" "+EMAIL);
        var input=new PartnerChatService.Input(UUID.randomUUID().toString(),UUID.randomUUID().toString(),0,"read attachment","auto",List.of(resource.id()),null,"chat",null,false);
        var turn=chat.send("office",input).turns().getLast();assertThat(turn.status()).isEqualTo("SUCCEEDED");assertThat(capturedText()).doesNotContain(SECRET,EMAIL);
        assertThat(turn.materialContext()).contains("[REDACTED]").doesNotContain(SECRET,EMAIL);assertThat(turn.piiGuardSummary().redactedCount()).isEqualTo(2);
    }
    @Test void sensitiveAttachmentBlocksBeforeModel()throws Exception {
        guard.setMode("block");var resource=resources.importMcp("office",UUID.randomUUID().toString(),SECRET);
        var input=new PartnerChatService.Input(UUID.randomUUID().toString(),UUID.randomUUID().toString(),0,"read attachment","auto",List.of(resource.id()),null,"chat",null,false);
        var turn=chat.send("office",input).turns().getLast();assertThat(turn.status()).isEqualTo("FAILED");assertThat(turn.error()).isEqualTo(PiiGuardService.BLOCKED_MESSAGE);assertThat(turn.materialContext()).isNull();verify(model,never()).call(any(Prompt.class));
    }
    @Test void workBriefIsRedactedBeforePersistenceAndOutboundPrompt()throws Exception {
        guard.setMode("redact");var input=new PartnerChatService.Input(UUID.randomUUID().toString(),UUID.randomUUID().toString(),0,"write summary","auto",List.of(),null,"work",new PartnerChatService.Brief("contact "+EMAIL,"summary","key "+SECRET),true);
        var turn=chat.send("office",input).turns().getLast();assertThat(turn.status()).isEqualTo("SUCCEEDED");assertThat(capturedText()).doesNotContain(EMAIL,SECRET);assertThat(json.writeValueAsString(turn.brief())).doesNotContain(EMAIL,SECRET);assertThat(turn.piiGuardSummary().redactedCount()).isEqualTo(2);
    }
    @Test void manusRedactsSystemHistoryToolResponsesAndArgumentsBeforeChatClient(){
        guard.setMode("redact");var agent=new YangbinManus(new ToolCallback[0],model);agent.setPiiGuard(guard);agent.setTraceStore(traces);
        agent.setSystemPrompt("system "+PHONE);agent.setMessageList(new ArrayList<>(List.of(new AssistantMessage("history "+EMAIL,Map.of(),List.of(new AssistantMessage.ToolCall("call1","function","lookup","{\"key\":\""+SECRET+"\"}"))),new ToolResponseMessage(List.of(new ToolResponseMessage.ToolResponse("call1","lookup",SECRET))))));
        assertThat(agent.run("message "+EMAIL)).contains("安全回复");assertThat(capturedText()).doesNotContain(EMAIL,PHONE,SECRET);assertThat(agent.getPiiGuardSummary().action()).isEqualTo("redacted");
        var captured=org.mockito.ArgumentCaptor.forClass(Prompt.class);verify(model).call(captured.capture());
        for(var message:captured.getValue().getInstructions()){
            if(message instanceof AssistantMessage assistant)for(var call:assistant.getToolCalls())assertThat(call.arguments()).contains("[REDACTED]").doesNotContain(SECRET);
            if(message instanceof ToolResponseMessage tool)for(var response:tool.getResponses())assertThat(response.responseData()).isEqualTo("[REDACTED]");
        }
    }
    @Test void manusBlockReturnsExplicitChineseMessageAndZeroUpstreamCalls(){
        guard.setMode("block");var agent=new YangbinManus(new ToolCallback[0],model);agent.setPiiGuard(guard);
        assertThat(agent.run(SECRET)).isEqualTo(PiiGuardService.BLOCKED_MESSAGE);assertThat(agent.getTerminalStatus()).isEqualTo("FAILED");assertThat(agent.getPiiGuardSummary().action()).isEqualTo("blocked");verify(model,never()).call(any(Prompt.class));
    }
    @Test void legacyTurnJsonStillDeserializesWithoutNewSummary()throws Exception {
        guard.setOutboundEnabled(false);var turn=send("normal message");var tree=json.valueToTree(turn);((com.fasterxml.jackson.databind.node.ObjectNode)tree).remove("piiGuardSummary");assertThat(json.treeToValue(tree,PartnerChatService.Turn.class).piiGuardSummary()).isNull();
    }
    private com.yangbin.yangbinaiagent.controller.AiController manusController(com.yangbin.yangbinaiagent.chatmemory.ManusConversations conversations){
        var controller=new com.yangbin.yangbinaiagent.controller.AiController();
        org.springframework.test.util.ReflectionTestUtils.setField(controller,"appChatModel",model);
        org.springframework.test.util.ReflectionTestUtils.setField(controller,"allTools",new ToolCallback[0]);
        org.springframework.test.util.ReflectionTestUtils.setField(controller,"modelProfiles",mock(com.yangbin.yangbinaiagent.models.ModelProfileService.class));
        org.springframework.test.util.ReflectionTestUtils.setField(controller,"privateChatModels",mock(com.yangbin.yangbinaiagent.models.PrivateChatModels.class));
        org.springframework.test.util.ReflectionTestUtils.setField(controller,"manusConversations",conversations);
        org.springframework.test.util.ReflectionTestUtils.setField(controller,"piiGuard",guard);
        org.springframework.test.util.ReflectionTestUtils.setField(controller,"traceStore",traces);return controller;
    }
    private String manusHttp(org.springframework.test.web.servlet.MockMvc mvc,String conversation,String request,String prompt)throws Exception{
        var result=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/ai/manus/chat").param("message",prompt).param("chatId",conversation).param("requestId",request)).andReturn();
        if(result.getRequest().isAsyncStarted()){result.getAsyncResult(5000);result=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch(result)).andReturn();}
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(org.springframework.http.MediaType.parseMediaType(result.getResponse().getContentType()).getCharset()).isEqualTo(java.nio.charset.StandardCharsets.UTF_8);
        return result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
    }
    @Test void manusControllerPersistsSummaryAndReplaysBadgeAfterRestartWithoutNewCall()throws Exception {
        guard.setMode("redact");var path=piiDir.resolve("manus-lifecycle");var conversations=new com.yangbin.yangbinaiagent.chatmemory.ManusConversations(json,path.toString());
        var controller=manusController(conversations);var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(controller).build();
        String conversation=UUID.randomUUID().toString(),request=UUID.randomUUID().toString();
        assertThat(manusHttp(mvc,conversation,request,"message "+SECRET)).contains("pii_guard","redacted","安全回复").doesNotContain(SECRET);
        var turn=conversations.get(conversation).turns().getLast();assertThat(turn.status()).isEqualTo("SUCCEEDED");assertThat(turn.piiGuardSummary().action()).isEqualTo("redacted");assertThat(turn.piiGuardSummary().redactedCount()).isEqualTo(1);
        var restarted=new com.yangbin.yangbinaiagent.chatmemory.ManusConversations(json,path.toString());
        var replayMvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(manusController(restarted)).build();
        assertThat(manusHttp(replayMvc,conversation,request,"message "+SECRET)).contains("pii_guard","redacted");verify(model,times(1)).call(any(Prompt.class));
        assertThat(Files.readString(path.resolve(piiUser.id()).resolve("manus").resolve(conversation+".json"))).doesNotContain(SECRET);
    }
    @Test void manusControllerBlockPersistsFailedBadgeAndDurableTraceWithNoModel()throws Exception {
        guard.setMode("block");var conversations=new com.yangbin.yangbinaiagent.chatmemory.ManusConversations(json,piiDir.resolve("blocked-manus").toString());
        var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(manusController(conversations)).build();
        String conversation=UUID.randomUUID().toString(),request=UUID.randomUUID().toString();
        assertThat(manusHttp(mvc,conversation,request,SECRET)).contains("pii_guard","blocked",PiiGuardService.BLOCKED_MESSAGE).doesNotContain(SECRET);
        var turn=conversations.get(conversation).turns().getLast();assertThat(turn.status()).isEqualTo("FAILED");assertThat(turn.prompt()).isEqualTo("[REDACTED]");assertThat(turn.piiGuardSummary().action()).isEqualTo("blocked");
        assertThat(manusHttp(mvc,conversation,request,SECRET)).contains("pii_guard","blocked");assertThat(conversations.get(conversation).turns()).hasSize(1);verify(model,never()).call(any(Prompt.class));
        var records=traces.listTraces(piiUser.id(),"FAILED",10);assertThat(records).hasSize(1);assertThat(records.getFirst().spans()).extracting(TaskTraceStore.TraceSpan::kind).containsExactly("pii_guard");
    }
    @Test void manusLegacyConstructorsAndRestartRetainOptionalSummary()throws Exception {
        var summary=new PiiGuardService.Summary("redacted",List.of("email"),1);var path=piiDir.resolve("restart-summary");
        var conversations=new com.yangbin.yangbinaiagent.chatmemory.ManusConversations(json,path.toString());String conversation=UUID.randomUUID().toString(),request=UUID.randomUUID().toString();
        conversations.reserve(conversation,request,"[REDACTED]",null,null,summary);
        var restarted=new com.yangbin.yangbinaiagent.chatmemory.ManusConversations(json,path.toString());var turn=restarted.get(conversation).turns().getFirst();assertThat(turn.status()).isEqualTo("INTERRUPTED");assertThat(turn.piiGuardSummary()).isEqualTo(summary);
        var legacy=new com.yangbin.yangbinaiagent.chatmemory.ManusConversations.Turn(request,"safe","answer","SUCCEEDED",null,"now");assertThat(legacy.piiGuardSummary()).isNull();
        var tree=json.valueToTree(legacy);((com.fasterxml.jackson.databind.node.ObjectNode)tree).remove("piiGuardSummary");assertThat(json.treeToValue(tree,com.yangbin.yangbinaiagent.chatmemory.ManusConversations.Turn.class).piiGuardSummary()).isNull();
    }
}
