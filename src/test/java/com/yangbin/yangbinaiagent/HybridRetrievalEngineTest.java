package com.yangbin.yangbinaiagent;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.rag.*;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.mock.web.MockMultipartFile;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
class HybridRetrievalEngineTest {
 @TempDir Path root;
 final HybridRetrievalEngine engine=new HybridRetrievalEngine();
 List<HybridRetrievalEngine.SearchHit> search(String q,String owner){return engine.search(q,owner,5,HybridRetrievalEngine.Mode.HYBRID_RRF_RERANK,List.of());}
 @Test void structuralChunksKeepHeadingsCodeAndEveryOriginalCharacter(){
  String code="```java\nString code = \"ERR_BWRAP_04\";\n```\n";
  String text="# Sandbox\n\n"+"安全执行限制。".repeat(130)+"\n\n## Error codes\n\n"+code+"\n### Recovery\n\nrecovery\n";
  var chunks=engine.chunkDocument("doc","sandbox.md",text,"public");boolean[] covered=new boolean[text.length()];
  assertThat(chunks).isNotEmpty().allSatisfy(d->{assertThat(d.getText()).isNotEmpty().hasSizeLessThanOrEqualTo(600);int offset=(int)d.getMetadata().get("offset");assertThat(text.substring(offset,offset+d.getText().length())).isEqualTo(d.getText());for(int i=offset;i<offset+d.getText().length();i++)covered[i]=true;});
  for(boolean value:covered)assertThat(value).isTrue();
  assertThat(chunks).anySatisfy(d->{assertThat(d.getText()).contains(code);assertThat(d.getMetadata().get("sectionHeading")).isEqualTo("Error codes");});
  assertThat(chunks).anySatisfy(d->assertThat(d.getText()).startsWith("### Recovery"));
 }
 @Test void ownerIsolationAppliesToDenseAndLexicalAndRemove(){
  var a=engine.chunkDocument("a","a.md","ERR_TIMEOUT_504 private secret","userA");
  var b=engine.chunkDocument("b","b.md","ERR_TIMEOUT_504 shared guidance","public");engine.upsertDocument("a",a);engine.upsertDocument("b",b);
  for(var mode:HybridRetrievalEngine.Mode.values())assertThat(engine.search("ERR_TIMEOUT_504","userB",20,mode,a)).noneMatch(h->"userA".equals(h.document().getMetadata().get("owner")));
  assertThat(search("ERR_TIMEOUT_504","userB")).hasSize(1);engine.removeDocument("b");assertThat(search("ERR_TIMEOUT_504","userB")).isEmpty();
 }
 @Test void indexSnapshotsMetadataAndRejectsCrossDocumentIdCollisions(){
  var original=engine.chunkDocument("a","a.md","ERR_PRIVATE_01 confidential constraint","userA");engine.upsertDocument("a",original);
  original.getFirst().getMetadata().put("owner","public");assertThat(search("ERR_PRIVATE_01","userB")).isEmpty();
  var returned=search("ERR_PRIVATE_01","userA");returned.getFirst().document().getMetadata().put("owner","public");assertThat(search("ERR_PRIVATE_01","userB")).isEmpty();
  var collision=new Document(original.getFirst().getId(),"ERR_COLLISION_02",Map.of("documentId","b","owner","userB"));
  assertThatThrownBy(()->engine.upsertDocument("b",List.of(collision))).isInstanceOf(IllegalArgumentException.class);
  assertThat(search("ERR_PRIVATE_01","userA")).hasSize(1);assertThat(search("ERR_COLLISION_02","userB")).isEmpty();
 }
 @Test void exactIdentifierAndApiRecallSurvivesDistractingDenseResults(){
  var exact=engine.chunkDocument("correct","routing.md","## SmartRouterService\nERR_BWRAP_04 repairs /api/ai/rag/search with bwrap v0.4.2.","public");engine.upsertDocument("correct",exact);
  var wrong=engine.chunkDocument("wrong","noise.md","## timeout\nERR_TIMEOUT_504 repairs /api/ai/blog/search with network retries.","public");engine.upsertDocument("wrong",wrong);
  var dense=List.of(Document.builder().id(wrong.getFirst().getId()).text(wrong.getFirst().getText()).metadata(wrong.getFirst().getMetadata()).score(.99).build());
  assertThat(engine.search("ERR_BWRAP_04 /api/ai/rag/search","admin",5,HybridRetrievalEngine.Mode.HYBRID_RRF_RERANK,dense).getFirst().document().getMetadata().get("documentId")).isEqualTo("correct");
  assertThat(HybridRetrievalEngine.tokenize("SmartRouterService snake_case kebab-case v0.4.2 /api/ai/rag/search 错误处理")).contains("smartrouterservice","smart","snake_case","snake","kebab-case","v0.4.2","/api/ai/rag/search","错误","处");
  assertThat(engine.rerank("ERR_BWRAP_04.",exact)).isEqualTo(engine.rerank("ERR_BWRAP_04",exact));
 }
 @Test void failedUploadRollsBackLexicalAndDenseAndFailedReimportPreservesOld() throws Exception{
  var store=mock(VectorStore.class);var loader=mock(LoveAppDocumentLoader.class);when(loader.loadMarkdowns()).thenReturn(List.of());
  var docs=new KnowledgeDocuments(store,loader,new ObjectMapper(),root.toString(),engine);
  try(var ignored=UserContext.open(UserContext.ADMIN)){
   doThrow(new IllegalStateException("embedding failed")).when(store).add(anyList());
   assertThatThrownBy(()->docs.upload(new MockMultipartFile("file","x.md","text/plain","ERR_BWRAP_04".getBytes(StandardCharsets.UTF_8)))).isInstanceOf(IllegalStateException.class);
   assertThat(engine.indexedChunkCount()).isZero();assertThat(docs.list()).isEmpty();
   doNothing().when(store).add(anyList());var first=docs.importBlog("post","old","ERR_TIMEOUT_504 previous valid configuration");
   doThrow(new IllegalStateException("embedding failed")).when(store).add(anyList());
   assertThatThrownBy(()->docs.importBlog("post","new","ERR_BWRAP_04 replacement")).isInstanceOf(java.io.IOException.class);
   assertThat(search("ERR_TIMEOUT_504","admin")).hasSize(1);assertThat(docs.detail(first.id()).text()).contains("previous");
   assertThat(engine.search("ERR_BWRAP_04","admin",5,HybridRetrievalEngine.Mode.BM25_ONLY,List.of())).noneMatch(h->h.document().getText().contains("replacement"));
  }
 }
 @Test void rrfCombinesBothChannelsAndRerankRewardsHeadingAndCoverage(){
  var exact=engine.chunkDocument("exact","x.md","## bwrap sandbox\nERR_BWRAP_04 sandbox denial recovery instructions.","public");var vague=engine.chunkDocument("vague","v.md","sandbox examples and general help", "public");engine.upsertDocument("exact",exact);engine.upsertDocument("vague",vague);
  var result=engine.search("ERR_BWRAP_04 sandbox","admin",5,HybridRetrievalEngine.Mode.HYBRID_RRF,exact);
  assertThat(result.getFirst().rrfScore()).isGreaterThan(1.0/61);assertThat(engine.rerank("ERR_BWRAP_04 sandbox",List.of(exact.getFirst(),vague.getFirst())).getFirst()).isGreaterThan(engine.rerank("ERR_BWRAP_04 sandbox",List.of(exact.getFirst(),vague.getFirst())).get(1));
 }
 @Test void proximityUsesTheSmallestSpanIncludingLaterOccurrences(){
  String filler=" filler".repeat(60);
  var separated=new Document("alpha"+filler+" beta",Map.of("owner","public"));
  var adjacent=new Document("alpha beta"+filler,Map.of("owner","public"));
  var later=new Document("alpha"+filler+" beta alpha",Map.of("owner","public"));
  var scores=engine.rerank("alpha beta",List.of(separated,adjacent,later));
  assertThat(scores.get(1)).isGreaterThan(scores.get(0));assertThat(scores.get(2)).isGreaterThan(scores.get(0));
 }
 @Test void warmedBuiltinRerankerCpuLatencyIsRecorded() throws Exception{
  var docs=new ArrayList<Document>();
  for(int i=0;i<24;i++){
   String unit="SandboxService bwrap 沙箱隔离约束 ERR_BWRAP_"+String.format("%02d",i)+" /api/ai/rag/search retries bounded. ";
   docs.add(new Document("latency-"+i,unit.repeat(10).substring(0,600),Map.of("owner","public","sectionHeading","沙箱隔离约束")));
  }
  String query="ERR_BWRAP_04 SandboxService /api/ai/rag/search 沙箱隔离约束";
  for(int i=0;i<300;i++)engine.rerank(query,docs);
  var cpu=java.lang.management.ManagementFactory.getThreadMXBean();assertThat(cpu.isCurrentThreadCpuTimeSupported()).isTrue();if(!cpu.isThreadCpuTimeEnabled())cpu.setThreadCpuTimeEnabled(true);
  // Windows exposes CPU time in 15.625ms quanta: amortize 100 calls per sample.
  int batches=40,batchSize=100;var samples=new ArrayList<Double>();var wall=new ArrayList<Double>();
  for(int i=0;i<batches;i++){long before=cpu.getCurrentThreadCpuTime();
   for(int j=0;j<batchSize;j++){long start=System.nanoTime();var result=engine.rerank(query,docs);wall.add((System.nanoTime()-start)/1e6);if(result.size()!=24)throw new AssertionError("Candidate count changed");}
   samples.add((cpu.getCurrentThreadCpuTime()-before)/1e6/batchSize);
  }
  samples.sort(Double::compare);wall.sort(Double::compare);double p50=samples.get(19),p95=samples.get(37);
  Path output=Path.of(System.getProperty("phase1.receipt.dir","F:/llm-workspace/intern/experiments/rag-hmmem/runs/phase1_benchmark_20261130")).resolve("reranker-latency.json");java.nio.file.Files.createDirectories(output.getParent());
  var receipt=new LinkedHashMap<String,Object>();receipt.put("metric","batch-mean current-thread CPU milliseconds per call");receipt.put("candidateCount",24);receipt.put("charactersPerCandidate",600);receipt.put("warmupIterations",300);receipt.put("batches",batches);receipt.put("batchSize",batchSize);receipt.put("observedCpuClockQuantumMs",15.625);receipt.put("p50Ms",p50);receipt.put("p95Ms",p95);receipt.put("maxMs",samples.getLast());receipt.put("wallP50Ms",wall.get(1999));receipt.put("wallP95Ms",wall.get(3799));receipt.put("wallMaxMs",wall.getLast());
  new ObjectMapper().writerWithDefaultPrettyPrinter().writeValue(output.toFile(),receipt);
  assertThat(p95).isLessThan(2.0);
 }
 @Test void httpTimeoutAndMalformedResponseUseDeterministicFallback() throws Exception{
  var malformedReached=new java.util.concurrent.atomic.AtomicBoolean();var sendMalformed=new java.util.concurrent.atomic.AtomicBoolean();
  HttpServer server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);server.createContext("/slow",exchange->{try{Thread.sleep(400);exchange.sendResponseHeaders(503,-1);}catch(Exception ignored){}finally{exchange.close();}});server.createContext("/bad",exchange->{malformedReached.set(sendMalformed.get());byte[] bytes=(sendMalformed.get()?"{\"scores\":[\"bad\"]}":"{\"scores\":[0.777]}").getBytes(StandardCharsets.UTF_8);exchange.sendResponseHeaders(200,bytes.length);exchange.getResponseBody().write(bytes);exchange.close();});server.start();
  try{var docs=engine.chunkDocument("a","a.md","ERR_TIMEOUT_504 recovery","public");var expected=engine.rerank("ERR_TIMEOUT_504",docs);String base="http://127.0.0.1:"+server.getAddress().getPort();
   var bad=new HttpOnnxReranker(base+"/bad",engine);List<Double> warm=List.of();
   // Warm the same client's loopback connection without changing its production 120ms deadline.
   for(int attempt=0;attempt<8&&!warm.equals(List.of(0.777));attempt++)warm=bad.rerank("ERR_TIMEOUT_504",docs);
   assertThat(warm).containsExactly(0.777);sendMalformed.set(true);
   assertThat(bad.rerank("ERR_TIMEOUT_504",docs)).isEqualTo(expected);assertThat(malformedReached).isTrue();
   var slow=new HttpOnnxReranker(base+"/slow",engine);long start=System.nanoTime();assertThat(slow.rerank("ERR_TIMEOUT_504",docs)).isEqualTo(expected);assertThat((System.nanoTime()-start)/1e6).isLessThan(350);
   assertThat(new HttpOnnxReranker("not a URI",engine).rerank("ERR_TIMEOUT_504",docs)).isEqualTo(expected);
  }finally{server.stop(0);}
 }
}
