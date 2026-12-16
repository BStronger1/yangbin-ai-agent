package com.yangbin.yangbinaiagent.coding;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.yangbin.yangbinaiagent.models.ModelProfileService;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.function.Consumer;

/** Narrow transport boundary; credentials never enter persisted requests or public DTOs. */
public interface CodingRuntime {
    record Availability(boolean available, String reason, String model) {}
    /** The host closes over the authenticated account; no caller-supplied owner reaches this boundary. */
    @FunctionalInterface interface KnowledgeSearchHandler {
        Map<String,Object> search(String query, int topK, String modality) throws Exception;
    }
    @FunctionalInterface interface ModeAwareKnowledgeSearch extends KnowledgeSearchHandler {
        Map<String,Object> search(String query,int topK,String modality,String mode) throws Exception;
        @Override default Map<String,Object> search(String query,int topK,String modality) throws Exception {
            return search(query,topK,modality,"hybrid");
        }
    }
    @FunctionalInterface interface ExternalMcpCallHandler {
        Map<String,Object> call(String serverId, String toolName, Map<String,Object> arguments) throws Exception;
    }
    @FunctionalInterface interface SkillLookupHandler {
        Map<String,Object> lookup(String query, String skillId, int limit) throws Exception;
    }
    record Request(String sessionId, Path workspace, Path sessionDir, String prompt, String approvalMode, boolean allowShell,
                   @JsonIgnore ModelProfileService.Resolved model, Path memoryFile, Map<String,Object> execution, @JsonIgnore CodingVisionInput vision,
                   @JsonIgnore KnowledgeSearchHandler knowledgeSearch, @JsonIgnore ExternalMcpCallHandler externalMcpCall,
                   @JsonIgnore SkillLookupHandler skillLookup) {
        public Request(String sessionId,Path workspace,Path sessionDir,String prompt,String approvalMode,boolean allowShell,ModelProfileService.Resolved model,Path memoryFile,Map<String,Object> execution,CodingVisionInput vision,KnowledgeSearchHandler knowledgeSearch,ExternalMcpCallHandler externalMcpCall){this(sessionId,workspace,sessionDir,prompt,approvalMode,allowShell,model,memoryFile,execution,vision,knowledgeSearch,externalMcpCall,null);}
        public Request(String sessionId,Path workspace,Path sessionDir,String prompt,String approvalMode,boolean allowShell,ModelProfileService.Resolved model,Path memoryFile,Map<String,Object> execution,CodingVisionInput vision,KnowledgeSearchHandler knowledgeSearch){this(sessionId,workspace,sessionDir,prompt,approvalMode,allowShell,model,memoryFile,execution,vision,knowledgeSearch,null);}
        public Request(String sessionId,Path workspace,Path sessionDir,String prompt,String approvalMode,boolean allowShell,ModelProfileService.Resolved model,Path memoryFile,Map<String,Object> execution,CodingVisionInput vision){this(sessionId,workspace,sessionDir,prompt,approvalMode,allowShell,model,memoryFile,execution,vision,null);}
        public Request(String sessionId,Path workspace,Path sessionDir,String prompt,String approvalMode,boolean allowShell,ModelProfileService.Resolved model,Path memoryFile,Map<String,Object> execution){this(sessionId,workspace,sessionDir,prompt,approvalMode,allowShell,model,memoryFile,execution,null);}
        public Request(String sessionId,Path workspace,Path sessionDir,String prompt,String approvalMode,boolean allowShell,ModelProfileService.Resolved model,Path memoryFile){this(sessionId,workspace,sessionDir,prompt,approvalMode,allowShell,model,memoryFile,null);}
        public Request(String sessionId,Path workspace,Path sessionDir,String prompt,String approvalMode,boolean allowShell,ModelProfileService.Resolved model){this(sessionId,workspace,sessionDir,prompt,approvalMode,allowShell,model,null);}
        public Request(String sessionId,Path workspace,Path sessionDir,String prompt,String approvalMode,boolean allowShell){this(sessionId,workspace,sessionDir,prompt,approvalMode,allowShell,null);}
    }
    Availability availability();
    default ModelProfileService.Snapshot systemDestination() {
        throw new IllegalStateException("运行时未提供可核验的模型接收方");
    }
    default Map<String,Object> shellAvailability(){return Map.of("available",false,"reason","Verified isolation is unavailable","workspace","read-only-snapshot","network",false);}
    default Availability availability(ModelProfileService.Resolved selected){return availability();}
    void run(Request request, Consumer<Map<String,Object>> events, BlockingQueue<Map<String,Object>> commands) throws Exception;
}
