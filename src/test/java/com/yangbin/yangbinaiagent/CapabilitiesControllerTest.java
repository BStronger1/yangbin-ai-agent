package com.yangbin.yangbinaiagent;
import com.yangbin.yangbinaiagent.controller.*;
import com.yangbin.yangbinaiagent.rag.*;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.mcp.SyncMcpToolCallbackProvider;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
class CapabilitiesControllerTest {
 @Test void providerConstructorEnrichesHybridResultsAndDenseConstructorStaysCompatible(){
  var engine=new HybridRetrievalEngine();var documents=engine.chunkDocument("routing","routing.md","## Timeout recovery\nERR_TIMEOUT_504 requires bounded retries.","public");engine.upsertDocument("routing",documents);
  var store=mock(VectorStore.class);when(store.similaritySearch(any(SearchRequest.class))).thenReturn(documents);
  var beans=new DefaultListableBeanFactory();beans.registerSingleton("engine",engine);beans.registerSingleton("verifier",new CitationVerifier());
  var service=new KnowledgeService(store,beans.getBeanProvider(HybridRetrievalEngine.class),beans.getBeanProvider(CitationVerifier.class));
  try(var ignored=UserContext.open(UserContext.ADMIN)){
   var found=service.search("ERR_TIMEOUT_504");assertThat(found).hasSize(1);Document hit=found.getFirst();assertThat(hit.getScore()).isPositive();assertThat(hit.getMetadata()).containsEntry("retrievalMode","hybrid_rrf_rerank").containsEntry("sectionHeading","Timeout recovery").containsKeys("bm25Score","denseScore","rrfScore","rerankScore","citationId","offset");
   assertThat(service.context("ERR_TIMEOUT_504")).contains("[资料1] routing.md (章节: Timeout recovery)");
   assertThat(new KnowledgeService(store).search("ERR_TIMEOUT_504")).isEqualTo(documents);
   assertThat(service.verifyCitations("ERR_TIMEOUT_504 requires bounded retries.[1]",List.of(new CitationVerifier.EvidenceChunk("one","routing.md",documents.getFirst().getText()))).faithfulnessScore()).isEqualTo(1.0);
  }
 }
 @Test void builtinEvaluationStillMeasuresThreeResultsAfterHybridTopFiveUpgrade(){
  var service=mock(KnowledgeService.class);var beans=new DefaultListableBeanFactory();beans.registerSingleton("knowledge",service);beans.registerSingleton("documents",mock(KnowledgeDocuments.class));
  var unrelated=new Document("unrelated",Map.of("filename","unrelated.md"));var match=new Document("relevant",Map.of("filename","单身篇恋爱篇已婚篇.md"));
  when(service.search(anyString())).thenReturn(List.of(unrelated,unrelated,unrelated,match,match));
  var controller=new KnowledgeController(beans.getBeanProvider(KnowledgeDocuments.class),beans.getBeanProvider(KnowledgeService.class));
  var result=(Map<?,?>)controller.evaluate();assertThat(result.get("hitAt3")).isEqualTo(0.0);
 }
 @Test void searchModesAndVerificationHttpContractRemainAdditive() throws Exception{
  var engine=new HybridRetrievalEngine();var documents=engine.chunkDocument("routing","routing.md","## Timeout recovery\nERR_TIMEOUT_504 requires bounded retries.","public");engine.upsertDocument("routing",documents);
  var store=mock(VectorStore.class);when(store.similaritySearch(any(SearchRequest.class))).thenReturn(documents);
  var beans=new DefaultListableBeanFactory();beans.registerSingleton("engine",engine);beans.registerSingleton("verifier",new CitationVerifier());
  var service=new KnowledgeService(store,beans.getBeanProvider(HybridRetrievalEngine.class),beans.getBeanProvider(CitationVerifier.class));beans.registerSingleton("knowledge",service);
  var capabilities=new CapabilitiesController(beans.getBeanProvider(KnowledgeService.class),beans.getBeanProvider(SyncMcpToolCallbackProvider.class),new ToolCallback[0]);
  var knowledge=new KnowledgeController(beans.getBeanProvider(KnowledgeDocuments.class),beans.getBeanProvider(KnowledgeService.class));
  var http=MockMvcBuilders.standaloneSetup(capabilities,knowledge).build();
  try(var ignored=UserContext.open(UserContext.ADMIN)){
   http.perform(get("/ai/rag/search").param("query","ERR_TIMEOUT_504")).andExpect(status().isOk()).andExpect(jsonPath("$[0].source").value("routing.md")).andExpect(jsonPath("$[0].content").exists()).andExpect(jsonPath("$[0].score").isNumber()).andExpect(jsonPath("$[0].retrievalMode").value("hybrid_rrf_rerank")).andExpect(jsonPath("$[0].sectionHeading").value("Timeout recovery")).andExpect(jsonPath("$[0].documentId").value("routing")).andExpect(jsonPath("$[0].durationMs").isNumber());
   http.perform(get("/ai/rag/search").param("query","ERR_TIMEOUT_504").param("mode","dense_only")).andExpect(status().isOk()).andExpect(jsonPath("$[0].retrievalMode").value("dense_only"));
   clearInvocations(store);http.perform(get("/ai/rag/search").param("query","ERR_TIMEOUT_504").param("mode","bm25_only")).andExpect(status().isOk()).andExpect(jsonPath("$[0].retrievalMode").value("bm25_only"));verifyNoInteractions(store);
   http.perform(post("/ai/knowledge/verify-citations").contentType(MediaType.APPLICATION_JSON).content("{\"answer\":\"ERR_TIMEOUT_504 requires bounded retries. [资料1]\",\"chunks\":[{\"id\":\"one\",\"source\":\"routing.md\",\"content\":\"ERR_TIMEOUT_504 requires bounded retries.\"}]}"))
      .andExpect(status().isOk()).andExpect(jsonPath("$.faithfulnessScore").value(1.0)).andExpect(jsonPath("$.citedSentenceCount").value(1)).andExpect(jsonPath("$.evidenceSpans[0].supported").value(true));
  }
 }
}
