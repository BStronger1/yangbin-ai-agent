package com.yangbin.yangbinaiagent.rag;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.controller.CapabilitiesController;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.mcp.SyncMcpToolCallbackProvider;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class MultimodalRetrievalTest {
    private final HybridRetrievalEngine engine=new HybridRetrievalEngine();
    private MultimodalDocumentParser.ParsedBlock block(String id,String modality,int page,String caption,String text){
        return new MultimodalDocumentParser.ParsedBlock(id,modality,page,"实验结果",caption,text,"preview-"+id);
    }
    @Test void largeTablesAndFiguresKeepCaptionsAndRowsInOneAtomicChunk(){
        String rows="variant | accuracy | latency\n"+"baseline | 98.5% | 42.3 ms\n".repeat(120);
        String points="step=1 accuracy=91.2%; step=2 accuracy=98.5%\n".repeat(60);
        var chunks=engine.chunkStructuredDocument("report","report.pdf",List.of(
            block("table-1","table",3,"Table 1: benchmark metrics",rows),
            block("figure-1","figure",4,"Figure 1: ablation curve",points)),"alice");
        assertThat(chunks).hasSize(2);
        assertThat(chunks.get(0).getText()).isEqualTo("Table 1: benchmark metrics\n"+rows);
        assertThat(chunks.get(1).getText()).isEqualTo("Figure 1: ablation curve\n"+points);
        assertThat(chunks.getFirst().getMetadata()).containsEntry("documentId","report").containsEntry("owner","alice")
            .containsEntry("modality","table").containsEntry("pageNo",3).containsEntry("blockId","table-1")
            .containsEntry("previewAssetId","preview-table-1").containsEntry("caption","Table 1: benchmark metrics");
    }
    @Test void structuredTextCanSplitWithoutLosingPageAndPreviewIdentity(){
        var chunks=engine.chunkStructuredDocument("report","report.pdf",List.of(block("text-1","text",2,"", "说明文字。".repeat(300))),"alice");
        assertThat(chunks).hasSizeGreaterThan(1).allSatisfy(d->{
            assertThat(d.getText()).hasSizeLessThanOrEqualTo(600);
            assertThat(d.getMetadata()).containsEntry("pageNo",2).containsEntry("blockId","text-1").containsEntry("previewAssetId","preview-text-1");
        });
        assertThat(chunks.stream().map(Document::getId).distinct().count()).isEqualTo(chunks.size());
    }
    @Test void everyRetrievalModeFiltersBothChannelsAndPreservesAccountIsolation(){
        var shared=engine.chunkStructuredDocument("shared","shared.pdf",List.of(block("table","table",3,"","latency 42.3 ms"),block("figure","figure",4,"","latency 42.3 ms")),"public");
        var secret=engine.chunkStructuredDocument("secret","secret.pdf",List.of(block("secret","table",3,"","latency 99.9 ms")),"alice");
        var legacy=engine.chunkDocument("legacy","legacy.md","latency protocol","public");
        engine.upsertDocument("shared",shared);engine.upsertDocument("secret",secret);engine.upsertDocument("legacy",legacy);
        var dense=new ArrayList<Document>();dense.addAll(secret);dense.addAll(shared);dense.addAll(legacy);
        for(var mode:HybridRetrievalEngine.Mode.values()){
            assertThat(engine.search("latency","bob",5,mode,dense,"table")).hasSize(1).allSatisfy(h->{
                assertThat(h.modality()).isEqualTo("table");assertThat(h.pageNo()).isEqualTo(3);
                assertThat(h.document().getMetadata()).containsEntry("documentId","shared");
            });
            assertThat(engine.search("latency","bob",5,mode,dense,"text")).hasSize(1).allSatisfy(h->assertThat(h.document().getMetadata()).containsEntry("documentId","legacy"));
        }
        assertThatThrownBy(()->engine.search("latency","bob",5,HybridRetrievalEngine.Mode.BM25_ONLY,dense,"video")).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void modalityBonusIsBoundedAndRequiresExplicitIntent(){
        var chunks=engine.chunkStructuredDocument("report","report.pdf",List.of(block("body","text",1,"","latency benchmark results"),block("table","table",2,"","latency benchmark results")),"public");
        engine.upsertDocument("report",chunks);
        for(String query:List.of("latency benchmark","latency table")){
            var base=engine.rerank(query,chunks);
            var hits=engine.search(query,"admin",5,HybridRetrievalEngine.Mode.HYBRID_RRF_RERANK,chunks);
            for(var hit:hits){int index=chunks.stream().map(Document::getId).toList().indexOf(hit.document().getId());double gain=hit.rerankScore()-base.get(index);
                if(query.contains("table")&&hit.modality().equals("table"))assertThat(gain).isPositive().isLessThanOrEqualTo(0.025000001);
                else assertThat(gain).isZero();
            }
        }
        assertThat(engine.search("latency table","admin",5,HybridRetrievalEngine.Mode.HYBRID_RRF,chunks)).allSatisfy(h->assertThat(h.rerankScore()).isZero());
    }
    @Test void legacyConstructorsAndDefaultAllKeepExistingTextScores(){
        var chunks=engine.chunkDocument("old","old.md","table compatibility latency","public");engine.upsertDocument("old",chunks);
        var previous=engine.search("table latency","admin",5,HybridRetrievalEngine.Mode.HYBRID_RRF_RERANK,chunks);
        var explicit=engine.search("table latency","admin",5,HybridRetrievalEngine.Mode.HYBRID_RRF_RERANK,chunks,"all");
        assertThat(previous.stream().map(HybridRetrievalEngine.SearchHit::finalScore).toList()).isEqualTo(explicit.stream().map(HybridRetrievalEngine.SearchHit::finalScore).toList());
        var hit=new HybridRetrievalEngine.SearchHit(chunks.getFirst(),1,0,0,0,0,"dense_only","old-0","",0);
        assertThat(hit.modality()).isEqualTo("text");assertThat(hit.pageNo()).isZero();assertThat(hit.previewAssetId()).isEmpty();
    }
    @Test void endpointFilterAndContextExposeStructuredMetadata() throws Exception {
        var chunks=engine.chunkStructuredDocument("report","report.pdf",List.of(block("table-1","table",3,"Latency table","latency 42.3 ms"),block("figure-1","figure",4,"Latency curve","latency 42.3 ms")),"public");engine.upsertDocument("report",chunks);
        var store=mock(VectorStore.class);when(store.similaritySearch(any(SearchRequest.class))).thenReturn(chunks);
        var beans=new DefaultListableBeanFactory();beans.registerSingleton("engine",engine);beans.registerSingleton("verifier",new CitationVerifier());
        var service=new KnowledgeService(store,beans.getBeanProvider(HybridRetrievalEngine.class),beans.getBeanProvider(CitationVerifier.class));beans.registerSingleton("knowledge",service);
        var controller=new CapabilitiesController(beans.getBeanProvider(KnowledgeService.class),beans.getBeanProvider(SyncMcpToolCallbackProvider.class),new ToolCallback[0]);
        var http=MockMvcBuilders.standaloneSetup(controller).build();
        try(var ignored=UserContext.open(UserContext.ADMIN)){
            http.perform(get("/ai/rag/search").param("query","latency").param("modality","table").param("mode","bm25_only"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1)).andExpect(jsonPath("$[0].modality").value("table"))
                .andExpect(jsonPath("$[0].pageNo").value(3)).andExpect(jsonPath("$[0].documentId").value("report"))
                .andExpect(jsonPath("$[0].previewAssetId").value("preview-table-1")).andExpect(jsonPath("$[0].caption").value("Latency table"));
            assertThat(service.context("latency table")).contains("第3页 · 表格","第4页 · 图表");
        }
    }
    @Test void percentageTamperingFailsDespiteHighChineseLexicalOverlap(){
        var evidence=List.of(new CitationVerifier.EvidenceChunk("t1","report.pdf","模型在验证集的准确率稳定达到 98.5%，优于原有方案。","table",3));
        var report=new CitationVerifier().verify("模型在验证集的准确率稳定达到 99.5%，优于原有方案[1]。",evidence);
        assertThat(report.evidenceSpans().getFirst().supportScore()).isGreaterThanOrEqualTo(.55);
        assertThat(report.supportedSentenceCount()).isZero();assertThat(report.evidenceSpans().getFirst().unsupportedNumericValues()).containsExactly("99.5%");
    }
    @Test void decimalsUnitsAndCurrencyAmountsCannotBeInvented(){
        var verifier=new CitationVerifier();
        for(var pair:List.of(new String[]{"42.3 ms","43.3 ms"},new String[]{"$1.2M","$1.3M"},new String[]{"0.812","0.912"},new String[]{"$1.2M","$1.2B"})){
            var evidence=List.of(new CitationVerifier.EvidenceChunk("f1","report.pdf","本次实验的重要核心指标最终稳定记录为 "+pair[0]+"。","figure",4));
            assertThat(verifier.verify("本次实验的重要核心指标最终稳定记录为 "+pair[1]+"[1]。",evidence).supportedSentenceCount()).isZero();
            assertThat(verifier.verify("本次实验的重要核心指标最终稳定记录为 "+pair[0]+"[1]。",evidence).supportedSentenceCount()).isEqualTo(1);
        }
    }
    @Test void onlyCitedEvidenceCanSupportAClaimAndWholeNumbersDoNotSubstringMatch(){
        var chunks=List.of(new CitationVerifier.EvidenceChunk("t1","a.pdf","模型准确率为 198.5%，当前方案经过完整验证。","table",2),new CitationVerifier.EvidenceChunk("t2","b.pdf","模型准确率为 98.5%，当前方案经过完整验证。","table",3));
        var verifier=new CitationVerifier();
        assertThat(verifier.verify("模型准确率为 98.5%，当前方案经过完整验证[1]。",chunks).supportedSentenceCount()).isZero();
        assertThat(verifier.verify("模型准确率为 98.5%，当前方案经过完整验证[2]。",chunks).supportedSentenceCount()).isEqualTo(1);
    }
    @Test void tableHeaderUnitsAndFormattingVariationsRemainSupported(){
        var chunks=List.of(new CitationVerifier.EvidenceChunk("t1","a.pdf","模型处理延迟最终记录（ms）：42.30。","table",3));
        assertThat(new CitationVerifier().verify("模型处理延迟最终记录：42.3 ms[1]。",chunks).supportedSentenceCount()).isEqualTo(1);
    }
    @Test void numericChecksApplyToPlainTextMetricsWithoutBreakingIdentifierClaims() throws Exception {
        var verifier=new CitationVerifier();var json=new ObjectMapper();
        var old=json.readValue("{\"id\":\"old\",\"source\":\"old.md\",\"content\":\"ERR_BWRAP_04 uses bwrap v0.4.2.\"}",CitationVerifier.EvidenceChunk.class);
        assertThat(verifier.verify("ERR_BWRAP_04 uses bwrap v0.4.2.[1]",List.of(old)).supportedSentenceCount()).isEqualTo(1);
        var text=new CitationVerifier.EvidenceChunk("old","old.md","模型在验证集的准确率稳定达到 98.5%，优于原有方案。");
        assertThat(verifier.verify("模型在验证集的准确率稳定达到 99.5%，优于原有方案[1]。",List.of(text)).supportedSentenceCount()).isZero();
    }
}
