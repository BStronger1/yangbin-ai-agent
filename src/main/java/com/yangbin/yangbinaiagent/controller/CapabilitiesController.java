package com.yangbin.yangbinaiagent.controller;
import com.yangbin.yangbinaiagent.rag.KnowledgeService;
import org.springframework.ai.mcp.SyncMcpToolCallbackProvider;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
import java.util.*;

@RestController
@RequestMapping("/ai")
public class CapabilitiesController {
    private final ObjectProvider<KnowledgeService> knowledge;
    private final ObjectProvider<SyncMcpToolCallbackProvider> mcp;
    private final ToolCallback[] tools;
    @org.springframework.beans.factory.annotation.Autowired(required=false) private com.yangbin.yangbinaiagent.coding.CodingRuntime runtime;
    @org.springframework.beans.factory.annotation.Autowired(required=false) private com.yangbin.yangbinaiagent.router.SmartRouterService smartRouter;
    public void setSmartRouter(com.yangbin.yangbinaiagent.router.SmartRouterService smartRouter){this.smartRouter=smartRouter;}
    public CapabilitiesController(ObjectProvider<KnowledgeService> knowledge,ObjectProvider<SyncMcpToolCallbackProvider> mcp,
                                  @Qualifier("allTools") ToolCallback[] tools) {
        this.knowledge=knowledge;this.mcp=mcp;this.tools=tools;
    }
    @GetMapping("/capabilities")
    public Map<String,Object> capabilities() {
        var user=com.yangbin.yangbinaiagent.security.UserContext.current();
        var names=Arrays.stream(com.yangbin.yangbinaiagent.security.ToolAccess.forUser(tools,user)).map(t->t.getToolDefinition().name()).toList();
        var mcpNames=mcp.getIfAvailable()==null?List.of():Arrays.stream(com.yangbin.yangbinaiagent.security.ToolAccess.forUser(mcp.getObject().getToolCallbacks(),user)).map(t->t.getToolDefinition().name()).toList();
        var router=Map.<String,Object>of("enabled",smartRouter!=null&&smartRouter.isEnabled(),
            "shadowOnly",smartRouter!=null&&smartRouter.isShadowOnlyForCurrentUser(),
            "canaryActive",smartRouter!=null&&smartRouter.isCanaryActiveForCurrentUser(),
            "defaultBudgetMode",smartRouter==null?"balanced":smartRouter.defaultBudgetMode(),
            "budgetModes",List.of("economy","balanced","quality"));
        return Map.of("rag",knowledge.getIfAvailable()!=null,"mcpTools",mcpNames,"terminal",names.contains("executeTerminalCommand")&&runtime!=null&&Boolean.TRUE.equals(runtime.shellAvailability().get("available")),"tools",names,"router",router);
    }
    public List<Map<String,Object>> search(String query){return search(query,"hybrid_rrf_rerank");}
    public List<Map<String,Object>> search(String query,String mode){return search(query,mode,"all");}
    @GetMapping("/rag/search")
    public List<Map<String,Object>> search(@RequestParam String query,@RequestParam(defaultValue="hybrid_rrf_rerank") String mode,@RequestParam(defaultValue="all") String modality) {
        if(knowledge.getIfAvailable()==null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"RAG disabled");
        long start=System.nanoTime();
        var results=knowledge.getObject().searchDetailed(query,com.yangbin.yangbinaiagent.security.UserContext.current().id(),5,com.yangbin.yangbinaiagent.rag.HybridRetrievalEngine.Mode.parse(mode),modality);
        double duration=(System.nanoTime()-start)/1_000_000.0;
        return results.stream().map(h->{var d=h.document();var row=new LinkedHashMap<String,Object>();
            row.put("source",d.getMetadata().getOrDefault("filename","unknown"));row.put("content",d.getText());row.put("score",h.finalScore());
            row.put("modality",h.modality());row.put("pageNo",h.pageNo());row.put("previewAssetId",h.previewAssetId());row.put("caption",h.caption());
            row.put("documentId",d.getMetadata().getOrDefault("documentId",""));row.put("sectionHeading",h.sectionHeading());row.put("retrievalMode",h.retrievalMode());row.put("bm25Score",h.bm25Score());row.put("denseScore",h.denseScore());row.put("rrfScore",h.rrfScore());row.put("rerankScore",h.rerankScore());row.put("citationId",h.citationId());row.put("offset",h.offset());row.put("durationMs",duration);return (Map<String,Object>)row;
        }).toList();
    }
}
