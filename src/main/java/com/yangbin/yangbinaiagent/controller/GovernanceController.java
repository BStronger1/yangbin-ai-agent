package com.yangbin.yangbinaiagent.controller;
import com.yangbin.yangbinaiagent.governance.ModelGovernance;
import com.yangbin.yangbinaiagent.governance.TaskTraceStore;
import com.yangbin.yangbinaiagent.governance.GovernanceAnalyticsService;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.springframework.web.bind.annotation.*;
@RestController
@RequestMapping("/ai/governance")
public class GovernanceController {
 private final ModelGovernance governance;
 @org.springframework.beans.factory.annotation.Autowired(required=false) private com.yangbin.yangbinaiagent.security.PiiGuardService piiGuard;
 public void setPiiGuard(com.yangbin.yangbinaiagent.security.PiiGuardService piiGuard){this.piiGuard=piiGuard;}
 @org.springframework.beans.factory.annotation.Autowired(required=false) private com.yangbin.yangbinaiagent.security.PromptInjectionGuard injectionGuard;
 public void setInjectionGuard(com.yangbin.yangbinaiagent.security.PromptInjectionGuard injectionGuard){this.injectionGuard=injectionGuard;}
 public record PiiScanRequest(String text) {}
 public record InjectionScanRequest(String sourceType, String text) {}
 @PostMapping("/pii-scan") public com.yangbin.yangbinaiagent.security.PiiGuardService.ScanResult piiScan(@RequestBody PiiScanRequest request){
  UserContext.current();
  if(piiGuard==null)throw new IllegalStateException("PII guard unavailable");
  try{return piiGuard.scan(request.text());}
  catch(IllegalArgumentException invalid){throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST,"Invalid PII scan input");}
 }
 @PostMapping("/injection-scan") public org.springframework.http.ResponseEntity<com.yangbin.yangbinaiagent.security.PromptInjectionGuard.InspectionResult> injectionScan(@RequestBody InjectionScanRequest request){
  String owner;
  try{owner=UserContext.current().id();}
  catch(IllegalStateException missing){throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.UNAUTHORIZED,"Authentication required");}
  if(injectionGuard==null)throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,"Prompt injection guard unavailable");
  if(request==null)throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST,"Invalid injection scan input");
  try{
   var result=injectionGuard.scanForApi(request.sourceType(),request.text());
   boolean blocked=result.detected()&&result.riskLevel().ordinal()>=com.yangbin.yangbinaiagent.security.PromptInjectionGuard.RiskLevel.HIGH.ordinal();
   injectionGuard.publishAudit(owner,null,null,com.yangbin.yangbinaiagent.runtime.AgentRuntimeEvent.Workspace.SYSTEM,request.sourceType(),result,blocked);
   return org.springframework.http.ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore()).body(result);
  }catch(IllegalArgumentException invalid){throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST,"Invalid injection scan input");}
 }
 @org.springframework.beans.factory.annotation.Autowired(required=false) private TaskTraceStore traceStore;
 public void setTraceStore(TaskTraceStore traceStore){this.traceStore=traceStore;}
 @org.springframework.beans.factory.annotation.Autowired(required=false) private GovernanceAnalyticsService analyticsService;
 public void setAnalyticsService(GovernanceAnalyticsService analyticsService){this.analyticsService=analyticsService;}
 @org.springframework.beans.factory.annotation.Autowired(required=false) private com.yangbin.yangbinaiagent.governance.RouterSimulatorService routerSimulator;
 public void setRouterSimulator(com.yangbin.yangbinaiagent.governance.RouterSimulatorService routerSimulator){this.routerSimulator=routerSimulator;}
 @PostMapping("/router/simulate") public org.springframework.http.ResponseEntity<com.yangbin.yangbinaiagent.governance.RouterSimulatorService.Simulation> simulateRouter(
   @RequestBody String body,@RequestParam java.util.Map<String,String> params){
  try{UserContext.current();}
  catch(IllegalStateException missing){throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.UNAUTHORIZED,"Authentication required");}
  if(!params.isEmpty())throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST,"Unsupported router simulation parameter");
  if(routerSimulator==null)throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,"Router simulation unavailable");
  try{return org.springframework.http.ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore())
    .body(routerSimulator.simulateCurrent(routerSimulator.parseRequest(body)));}
  catch(IllegalArgumentException invalid){throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST,"Invalid router simulation input");}
  catch(IllegalStateException unavailable){throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,"Router simulation unavailable");}
 }
 @org.springframework.beans.factory.annotation.Autowired(required=false) private com.yangbin.yangbinaiagent.governance.FlywheelExportService flywheel;
 public void setFlywheel(com.yangbin.yangbinaiagent.governance.FlywheelExportService flywheel){this.flywheel=flywheel;}
 public GovernanceController(ModelGovernance governance){this.governance=governance;}
 @GetMapping({"", "/summary"}) public Object summary(){var summary=governance.summary();return flywheel==null?summary:flywheel.withStats(summary);}
 @GetMapping("/flywheel/export") public Object exportFlywheel(@RequestParam java.util.Map<String,String> params){
  requireCurrentFlywheelOwner(params);return org.springframework.http.ResponseEntity.ok()
   .cacheControl(org.springframework.http.CacheControl.noStore())
   .header("Content-Disposition","attachment; filename=\"flywheel-v1.json\"").body(readFlywheel(true));
 }
 @GetMapping("/flywheel/stats") public Object flywheelStats(@RequestParam java.util.Map<String,String> params){
  requireCurrentFlywheelOwner(params);return org.springframework.http.ResponseEntity.ok()
   .cacheControl(org.springframework.http.CacheControl.noStore()).body(readFlywheel(false));
 }
 @GetMapping("/events") public Object events(){return governance.events();}
 @GetMapping("/traces") public Object traces(@RequestParam(required=false) String status,@RequestParam(defaultValue="50") int limit){
  String owner=UserContext.current().id();return traceStore==null?java.util.List.of():traceStore.listTraces(owner,status,limit);
 }
 @GetMapping("/traces/query") public TaskTraceStore.TraceQueryResult queryTraces(@RequestParam java.util.Map<String,String> params){
  String owner=requireAnalyticsOwner(params);
  try{
   var query=TaskTraceStore.TraceQuery.fromParameters(params);
   if(traceStore==null)throw new IllegalStateException("Trace storage unavailable");
   return traceStore.queryTraces(owner,query);
  }catch(IllegalArgumentException invalid){throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST,invalid.getMessage());}
  catch(IllegalStateException unavailable){throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,"Trace query unavailable");}
 }
 @GetMapping("/analytics") public GovernanceAnalyticsService.Analytics analytics(@RequestParam java.util.Map<String,String> params){
  requireAnalyticsOwner(params);requireAnalyticsParameters(params,java.util.Set.of());
  try{return analyticsRequired().analyticsCurrent();}
  catch(IllegalStateException unavailable){throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,"Analytics unavailable");}
 }
 @GetMapping("/analytics/export") public org.springframework.http.ResponseEntity<String> exportAnalytics(@RequestParam java.util.Map<String,String> params){
  requireAnalyticsOwner(params);requireAnalyticsParameters(params,java.util.Set.of("format"));
  String format=params.getOrDefault("format","json");
  if(!java.util.Set.of("csv","json").contains(format))throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST,"format must be csv or json");
  try{
   var service=analyticsRequired();String body=format.equals("csv")?service.exportCsvCurrent():service.exportJsonCurrent();
   return org.springframework.http.ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore())
    .contentType(org.springframework.http.MediaType.parseMediaType(format.equals("csv")?"text/csv;charset=UTF-8":"application/json;charset=UTF-8"))
    .header("X-Content-Type-Options","nosniff").header("Content-Disposition","attachment; filename=\"analytics-v1."+format+"\"").body(body);
  }catch(IllegalStateException unavailable){throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,"Analytics export unavailable");}
 }
 @GetMapping("/traces/{traceId}") public Object trace(@PathVariable String traceId){return tracesRequired().getTrace(UserContext.current().id(),traceId);}
 @PostMapping("/traces/{traceId}/export-eval") public Object exportEval(@PathVariable String traceId){return tracesRequired().exportEvalCase(UserContext.current().id(),traceId);}
 private TaskTraceStore tracesRequired(){if(traceStore==null)throw new IllegalArgumentException("Trace not found");return traceStore;}
 private static String requireAnalyticsOwner(java.util.Map<String,String> params){
  String owner;
  try{owner=UserContext.current().id();}
  catch(IllegalStateException missing){throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.UNAUTHORIZED,"Authentication required");}
  for(String key:params.keySet())if(java.util.Set.of("owner","ownerid","userid","owner_id","user_id").contains(key.toLowerCase(java.util.Locale.ROOT)))
   throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN,"Analytics are current-account only");
  return owner;
 }
 private static void requireAnalyticsParameters(java.util.Map<String,String> params,java.util.Set<String> allowed){
  if(!allowed.containsAll(params.keySet()))throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST,"Unsupported analytics parameter");
 }
 private GovernanceAnalyticsService analyticsRequired(){
  if(analyticsService==null)throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,"Analytics unavailable");return analyticsService;
 }
 private static void requireCurrentFlywheelOwner(java.util.Map<String,String> params){
  UserContext.current();
  for(String key:java.util.List.of("owner", "ownerId", "userId"))if(params.containsKey(key))
   throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN,"Flywheel export is current-account only");
 }
 private com.yangbin.yangbinaiagent.governance.FlywheelExportService flywheelRequired(){
  if(flywheel==null)throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,"Flywheel unavailable");return flywheel;
 }
 private Object readFlywheel(boolean export){
  var service=flywheelRequired();
  try{return export?service.exportCurrent():service.statsCurrent();}
  catch(IllegalStateException unavailable){throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,"Flywheel unavailable");}
 }
}
