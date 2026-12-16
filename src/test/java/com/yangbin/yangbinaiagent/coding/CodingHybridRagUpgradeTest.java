package com.yangbin.yangbinaiagent.coding;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.rag.CitationVerifier;
import com.yangbin.yangbinaiagent.rag.HybridRetrievalEngine;
import com.yangbin.yangbinaiagent.rag.KnowledgeService;
import com.yangbin.yangbinaiagent.runtime.AgentEventBus;
import com.yangbin.yangbinaiagent.runtime.AgentRuntimeEvent;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class CodingHybridRagUpgradeTest {
    @TempDir Path root;
    final UserContext.User owner=new UserContext.User("a".repeat(32),"user");
    final UserContext.User other=new UserContext.User("b".repeat(32),"user");
    final HybridRetrievalEngine engine=new HybridRetrievalEngine();
    final VectorStore store=mock(VectorStore.class);
    final AgentEventBus bus=new AgentEventBus();
    final CompletableFuture<CodingRuntime.Request> captured=new CompletableFuture<>();
    UserContext.Scope scope;
    CodingService service;
    String project;
    Document relevant;

    @BeforeEach void setup() throws Exception {
        scope=UserContext.open(owner);
        var runtime=new CodingRuntime(){
            public Availability availability(){return new Availability(true,"","fixture");}
            public void run(Request request,Consumer<Map<String,Object>> events,BlockingQueue<Map<String,Object>> commands){captured.complete(request);}
        };
        service=new CodingService(new ObjectMapper(),runtime,root.toString(),false);
        var beans=new StaticListableBeanFactory();
        beans.addBean("index",engine);
        var knowledge=new KnowledgeService(store,beans.getBeanProvider(HybridRetrievalEngine.class),beans.getBeanProvider(CitationVerifier.class));
        ReflectionTestUtils.setField(service,"knowledgeService",knowledge);
        ReflectionTestUtils.setField(service,"retrievalEngine",engine);
        ReflectionTestUtils.setField(service,"eventBus",bus);
        project=service.createProject(new CodingService.ProjectInput("fixture")).id();
        index("noise","public","text","login login login");
        relevant=index("guide",owner.id(),"text","login authentication private-guide");
        index("foreign",other.id(),"text","login foreign-secret");
    }
    @AfterEach void close(){service.close();scope.close();}
    Document index(String id,String account,String modality,String text){
        var doc=new Document(id,text,Map.of("owner",account,"documentId",id,"modality",modality,"filename",id+".md"));
        engine.upsertDocument(id,List.of(doc));return doc;
    }
    static String id(){return UUID.randomUUID().toString();}
    Map<String,Object> search(String query) throws Exception {return service.knowledgeSearch(project,id(),query,5,"all");}
    @SuppressWarnings("unchecked") static List<String> ids(Map<String,Object> result){
        return ((List<Map<String,Object>>)result.get("hits")).stream().map(hit->(String)hit.get("documentId")).toList();
    }
    CodingRuntime.Request submit(String mode,boolean grant)throws Exception {
        var session=service.createSession(new CodingService.SessionInput(project,"fixture","allow"));
        service.submit(session.id,new CodingService.TurnInput(id(),"inspect",session.revision,"allow",null,null,mode,null,null,false,null,null,grant));
        var request=captured.get(5,TimeUnit.SECONDS);
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
        while("RUNNING".equals(service.session(session.id).status)&&System.nanoTime()<end)Thread.sleep(10);
        return request;
    }
    @Test void denseVotePromotesRelevantSynonymOverRepeatedKeyword()throws Exception {
        assertThat(ids(search("login"))).startsWith("noise");
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(relevant));
        var result=search("login");
        assertThat(ids(result)).containsExactly("guide","noise");
        assertThat(result).containsEntry("retrievalMode","hybrid_rrf").containsEntry("rerankApplied",true);
        assertThat((Long)result.get("latencyMs")).isNotNegative();
    }
    @Test void semanticCandidateWithoutAnySharedTermIsRecalled()throws Exception {
        assertThat(ids(search("signin"))).isEmpty();
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(relevant));
        assertThat(ids(search("signin"))).containsExactly("guide");
    }
    @Test void embeddingFailureFallsBackWithoutLeakingProviderMessage()throws Exception {
        when(store.similaritySearch(any(SearchRequest.class))).thenThrow(new IllegalStateException("private-provider"));
        var result=search("login");
        assertThat(result).containsEntry("retrievalMode","bm25_fallback").containsEntry("rerankApplied",false);
        assertThat(ids(result)).containsExactly("noise","guide");
        assertThat(result.toString()).doesNotContain("private-provider");
        assertThat(bus.recent(owner.id(),1).getFirst().metrics()).containsEntry("fallback",true);
    }
    @Test void disabledRagBeanKeepsLocalIndexAvailable()throws Exception {
        ReflectionTestUtils.setField(service,"knowledgeService",null);
        assertThat(search("login")).containsEntry("retrievalMode","bm25_fallback");
        verifyNoInteractions(store);
    }
    @Test void wrongModalityDoesNotCountAsSuccessfulFusion()throws Exception {
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(relevant));
        var result=service.knowledgeSearch(project,id(),"login",5,"table");
        assertThat(result).containsEntry("retrievalMode","bm25_fallback");assertThat(ids(result)).isEmpty();
    }
    @Test void ignoresForeignAndOwnerlessDenseRowsEvenIfStoreIgnoresFilter()throws Exception {
        var foreign=index("untrusted",other.id(),"text","login secret");
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(foreign,new Document("secret"),relevant));
        assertThat(ids(search("login"))).containsExactly("guide","noise");
        assertThat(bus.recent(other.id(),5)).isEmpty();
    }
    @Test void unauthorizedProjectCannotTriggerDenseLookup() {
        try(var ignored=UserContext.open(other)){
            assertThatThrownBy(()->search("login")).isInstanceOf(ResponseStatusException.class);
        }
        verifyNoInteractions(store);assertThat(bus.recent(other.id(),1)).isEmpty();
    }
    @Test void handlerRestoresSubmittingIdentityAndHonorsBm25()throws Exception {
        var request=submit("react",false);
        try(var ignored=UserContext.open(other)){
            var handler=(CodingRuntime.ModeAwareKnowledgeSearch)request.knowledgeSearch();
            assertThat(ids(handler.search("login",5,"all","bm25"))).containsExactly("noise","guide");
            assertThatThrownBy(()->handler.search("login",5,"all","remote")).isInstanceOf(IllegalArgumentException.class);
            assertThat(UserContext.current()).isEqualTo(other);
        }
        verifyNoInteractions(store);
    }
    @Test void teamWithoutGrantHasNoKnowledgeCallback()throws Exception {
        var request=submit("team",false);
        assertThat(request.knowledgeSearch()).isNull();assertThat(request.execution()).doesNotContainKey("teamReadOnlyAllowed");
    }
    @Test void explicitReadOnlyTeamUsesOnlyLocalIndexEvenForDefaultHybrid()throws Exception {
        var request=submit("team",true);
        assertThat(request.execution()).containsEntry("teamReadOnlyAllowed",true);
        assertThat(request.allowShell()).isFalse();assertThat(request.externalMcpCall()).isNull();
        var result=request.knowledgeSearch().search("login",5,"all");
        assertThat(result).containsEntry("retrievalMode","bm25_fallback");
        assertThat(ids(result)).containsExactly("noise","guide");verifyNoInteractions(store);
    }
    @Test void eventContainsOnlyTypedMetricsNotTextOrCitations()throws Exception {
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(relevant));
        bus.subscribe(event->{throw new IllegalStateException("observer failure");});
        var result=search("signin");
        var event=bus.recent(owner.id(),1).getFirst();
        assertThat(event.eventType()).isEqualTo(AgentRuntimeEvent.EventType.CODING_KNOWLEDGE_SEARCH);
        assertThat(event.workspace()).isEqualTo(AgentRuntimeEvent.Workspace.CODING);
        assertThat(event.metrics()).containsExactlyInAnyOrderEntriesOf(Map.of("retrievalMode","hybrid_rrf","hitCount",1L,
            "rerankApplied",true,"fallback",false,"latencyMs",result.get("latencyMs")));
        assertThat(event.toString()).doesNotContain("signin","guide","login");
    }
    @Test void eventRejectsArbitraryModeAndUntrustedFields(){
        var event=new AgentRuntimeEvent(null,null,null,owner.id(),AgentRuntimeEvent.Workspace.CODING,
            AgentRuntimeEvent.Stage.EXECUTION,AgentRuntimeEvent.EventType.CODING_KNOWLEDGE_SEARCH,
            AgentRuntimeEvent.Status.SUCCEEDED,0,Map.of("query","secret","retrievalMode","secret","hitCount",-1));
        assertThat(event.metrics()).isEmpty();
    }
}
