package com.yangbin.yangbinaiagent.controller;
import com.yangbin.yangbinaiagent.governance.ModelGovernance;
import com.yangbin.yangbinaiagent.governance.TaskTraceStore;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.springframework.web.bind.annotation.*;
@RestController
@RequestMapping("/ai/governance")
public class GovernanceController {
 private final ModelGovernance governance;
 @org.springframework.beans.factory.annotation.Autowired(required=false) private com.yangbin.yangbinaiagent.security.PiiGuardService piiGuard;
 public void setPiiGuard(com.yangbin.yangbinaiagent.security.PiiGuardService piiGuard){this.piiGuard=piiGuard;}
 public record PiiScanRequest(String text) {}
 @PostMapping("/pii-scan") public com.yangbin.yangbinaiagent.security.PiiGuardService.ScanResult piiScan(@RequestBody PiiScanRequest request){
  UserContext.current();
  if(piiGuard==null)throw new IllegalStateException("PII guard unavailable");
  try{return piiGuard.scan(request.text());}
  catch(IllegalArgumentException invalid){throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST,"Invalid PII scan input");}
 }
 @org.springframework.beans.factory.annotation.Autowired(required=false) private TaskTraceStore traceStore;
 public void setTraceStore(TaskTraceStore traceStore){this.traceStore=traceStore;}
 public GovernanceController(ModelGovernance governance){this.governance=governance;}
 @GetMapping public Object summary(){return governance.summary();}
 @GetMapping("/events") public Object events(){return governance.events();}
 @GetMapping("/traces") public Object traces(@RequestParam(required=false) String status,@RequestParam(defaultValue="50") int limit){
  String owner=UserContext.current().id();return traceStore==null?java.util.List.of():traceStore.listTraces(owner,status,limit);
 }
 @GetMapping("/traces/{traceId}") public Object trace(@PathVariable String traceId){return tracesRequired().getTrace(UserContext.current().id(),traceId);}
 @PostMapping("/traces/{traceId}/export-eval") public Object exportEval(@PathVariable String traceId){return tracesRequired().exportEvalCase(UserContext.current().id(),traceId);}
 private TaskTraceStore tracesRequired(){if(traceStore==null)throw new IllegalArgumentException("Trace not found");return traceStore;}
}
