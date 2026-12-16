package com.yangbin.yangbinaiagent.rag;

import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import java.util.*;
import com.yangbin.yangbinaiagent.security.UserContext;

@Service
@ConditionalOnProperty(name="app.rag.enabled",havingValue="true")
public class KnowledgeService {
    @Autowired(required=false) private com.yangbin.yangbinaiagent.governance.TaskTraceStore traceStore;
    public void setTraceStore(com.yangbin.yangbinaiagent.governance.TaskTraceStore traceStore){this.traceStore=traceStore;}
    private final VectorStore store;
    private final HybridRetrievalEngine engine;
    private final CitationVerifier verifier;
    public KnowledgeService(@Qualifier("loveAppVectorStore") VectorStore store){this.store=store;this.engine=null;this.verifier=new CitationVerifier();}
    @Autowired public KnowledgeService(@Qualifier("loveAppVectorStore") VectorStore store,ObjectProvider<HybridRetrievalEngine> engines,ObjectProvider<CitationVerifier> verifiers){
        this.store=store;this.engine=engines.getIfAvailable();this.verifier=verifiers.getIfAvailable(CitationVerifier::new);
    }
    private void validate(String query,String owner){
        if(!UserContext.validId(owner))throw new IllegalArgumentException("Invalid owner");
        if(query==null||query.isBlank()||query.length()>4000)throw new IllegalArgumentException("Query must contain 1-4000 characters");
    }
    public List<Document> search(String query){return search(query,UserContext.current().id());}
    public List<Document> search(String query,String owner){
        validate(query,owner);
        if(engine!=null&&engine.hasIndexedChunks())return searchDetailed(query,owner,5,HybridRetrievalEngine.Mode.HYBRID_RRF_RERANK).stream().map(KnowledgeService::enrich).toList();
        long started=System.nanoTime();
        try { synchronized(store){var result=dense(query,owner,3);recordRetrieval(owner,"DENSE_ONLY",started,result.size(),"SUCCEEDED");return result;} }
        catch(RuntimeException failure){recordRetrieval(owner,"DENSE_ONLY",started,0,"FAILED");throw failure;}
    }
    private List<Document> dense(String query,String owner,int topK){
        return dense(query,owner,topK,"all");
    }
    private List<Document> dense(String query,String owner,int topK,String modality){
        String filter="owner == 'public' || owner == '"+owner+"'";
        // Missing modality metadata denotes a legacy text chunk, so text filtering happens locally.
        if(!"all".equals(modality)&&!"text".equals(modality))filter="("+filter+") && modality == '"+modality+"'";
        var found=store.similaritySearch(SearchRequest.builder().query(query).topK("text".equals(modality)?Math.max(topK,100):topK).similarityThreshold(0.25).filterExpression(filter).build());
        return found==null?List.of():found.stream().filter(d->"public".equals(d.getMetadata().get("owner"))||owner.equals(d.getMetadata().get("owner"))).toList();
    }
    public List<HybridRetrievalEngine.SearchHit> searchDetailed(String query,String owner,int topK,HybridRetrievalEngine.Mode mode){
        return searchDetailed(query,owner,topK,mode,"all");
    }
    public List<HybridRetrievalEngine.SearchHit> searchDetailed(String query,String owner,int topK,HybridRetrievalEngine.Mode mode,String modalityFilter){
        validate(query,owner);if(topK<1||topK>100)throw new IllegalArgumentException("topK must be 1-100");
        String modality=HybridRetrievalEngine.normalizeModalityFilter(modalityFilter);
        long started=System.nanoTime();
        String selectedMode="DENSE_ONLY";
        try {
        synchronized(store){
            boolean indexed=engine!=null&&engine.hasIndexedChunks();var selected=indexed?Objects.requireNonNull(mode):HybridRetrievalEngine.Mode.DENSE_ONLY;
            selectedMode=selected.name();
            List<Document> candidates=List.of();if(selected!=HybridRetrievalEngine.Mode.BM25_ONLY){try{candidates=dense(query,owner,selected==HybridRetrievalEngine.Mode.DENSE_ONLY?topK:12,modality);}catch(RuntimeException failure){if(selected==HybridRetrievalEngine.Mode.DENSE_ONLY)throw failure;}}
            var result=(indexed?engine:new HybridRetrievalEngine()).search(query,owner,topK,selected,candidates,modality);
            recordRetrieval(owner,selectedMode,started,result.size(),"SUCCEEDED");return result;
        }
        }catch(RuntimeException failure){recordRetrieval(owner,selectedMode,started,0,"FAILED");throw failure;}
    }
    /** No caller-selected owner. Empty means the caller must use the local lexical index. */
    public Optional<List<HybridRetrievalEngine.SearchHit>> searchCodingHybrid(String query,int topK,String modalityFilter) {
        String owner=UserContext.current().id();
        validate(query,owner);
        if(topK<1||topK>10)throw new IllegalArgumentException("Invalid coding topK");
        String modality=HybridRetrievalEngine.normalizeModalityFilter(modalityFilter);
        if(store==null||engine==null||!engine.hasIndexedChunks())return Optional.empty();
        synchronized(store){
            List<Document> candidates;
            try {
                candidates=dense(query,owner,12,modality).stream()
                    .filter(d->HybridRetrievalEngine.matchesModality(d,modality)).toList();
            } catch(RuntimeException unavailable) {
                return Optional.empty();
            }
            // Do not report RRF or run a reranker on a lexical-only result.
            if(candidates.isEmpty())return Optional.empty();
            return Optional.of(engine.search(query,owner,topK,HybridRetrievalEngine.Mode.HYBRID_RRF_RERANK,candidates,modality));
        }
    }
    private void recordRetrieval(String owner,String mode,long started,int hitCount,String status){
        if(traceStore==null)return;
        long duration=Math.max(0,(System.nanoTime()-started)/1_000_000);
        try{traceStore.recordSpan(owner,org.slf4j.MDC.get("requestId"),"rag","retrieval",status,duration,
                Map.of("retrievalMode",mode,"hitCount",hitCount,"durationMs",duration));}
        catch(RuntimeException ignored){/* Optional replay must not alter retrieval results. */}
    }
    public static Document enrich(HybridRetrievalEngine.SearchHit hit){
        var metadata=new HashMap<>(hit.document().getMetadata());metadata.put("retrievalMode",hit.retrievalMode());metadata.put("sectionHeading",hit.sectionHeading());metadata.put("bm25Score",hit.bm25Score());metadata.put("denseScore",hit.denseScore());metadata.put("rrfScore",hit.rrfScore());metadata.put("rerankScore",hit.rerankScore());metadata.put("citationId",hit.citationId());metadata.put("offset",hit.offset());
        metadata.put("modality",hit.modality());metadata.put("pageNo",hit.pageNo());metadata.put("previewAssetId",hit.previewAssetId());metadata.put("caption",hit.caption());
        return Document.builder().id(hit.document().getId()).text(hit.document().getText()).metadata(metadata).score(hit.finalScore()).build();
    }
    public CitationVerifier.Report verifyCitations(String answer,List<CitationVerifier.EvidenceChunk> chunks){return verifier.verify(answer,chunks);}
    public String context(String query){
        var documents=search(query);if(documents.isEmpty())return "知识库未找到相关资料。请明确说明这一点，不要虚构知识库证据。";
        var result=new StringBuilder();for(int i=0;i<documents.size();i++){var d=documents.get(i);result.append("[资料").append(i+1).append("] ").append(d.getMetadata().getOrDefault("filename","unknown"));
            Object page=d.getMetadata().get("pageNo");String modality=String.valueOf(d.getMetadata().getOrDefault("modality","text"));
            if(page instanceof Number number&&number.intValue()>0)result.append(" · 第").append(number.intValue()).append("页");
            if(d.getMetadata().containsKey("blockId")||!"text".equals(modality)||(page instanceof Number number&&number.intValue()>0))result.append(" · ").append(switch(modality){case "table"->"表格";case "figure"->"图表";case "ocr_page"->"扫描页";default->"正文";});
            String heading=String.valueOf(d.getMetadata().getOrDefault("sectionHeading",""));if(!heading.isBlank())result.append(" (章节: ").append(heading).append(")");result.append("\n").append(d.getText()).append("\n\n");}return result.toString();
    }
}
