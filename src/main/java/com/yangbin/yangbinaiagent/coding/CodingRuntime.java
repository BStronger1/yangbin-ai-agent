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
    record Request(String sessionId, Path workspace, Path sessionDir, String prompt, String approvalMode, boolean allowShell,
                   @JsonIgnore ModelProfileService.Resolved model, Path memoryFile, Map<String,Object> execution, @JsonIgnore CodingVisionInput vision) {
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
