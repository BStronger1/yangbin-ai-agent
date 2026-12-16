package com.yangbin.yangbinaiagent.controller;
import com.fasterxml.jackson.databind.JsonNode;
import com.yangbin.yangbinaiagent.memory.MemoryHierarchyService;
import com.yangbin.yangbinaiagent.memory.MemoryHierarchyService.HierarchicalMemory;
import com.yangbin.yangbinaiagent.memory.MemoryHierarchyService.Tier;
import com.yangbin.yangbinaiagent.memory.MemoryService;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.util.Map;
@RestController
@RequestMapping("/ai")
public class MemoryController {
 private static final String CODING="/coding/projects/{projectId}/memory", PROJECT="/projects/{projectId}/memory";
 private final MemoryService service;
 private final MemoryHierarchyService hierarchy;
 @Autowired public MemoryController(MemoryService service, MemoryHierarchyService hierarchy){this.service=service;this.hierarchy=hierarchy;}
 public MemoryController(MemoryService service){this(service,null);}
 private MemoryHierarchyService requireHierarchy(){if(hierarchy==null)throw new IllegalStateException("分层记忆服务未启用");return hierarchy;}
 public record HierarchyUpsertRequest(String projectId,String sourceTurnId,Tier tier,String key,String summary,double salience,java.util.List<String> tags){}
 public record PromoteRequest(Tier targetTier){}
 public record VaultImportRequest(String projectId,String vaultMarkdown){}
 private static void requireUser(){try{UserContext.current();}catch(IllegalStateException m){throw new MemoryService.ConsolidationUnauthorizedException();}}
 @GetMapping("/memory/hierarchy") public Object listHierarchy(@RequestParam(required=false) String projectId,@RequestParam(required=false) Tier tier){requireUser();return requireHierarchy().list(projectId,tier);}
 @PostMapping("/memory/hierarchy") public HierarchicalMemory upsertHierarchy(@RequestBody HierarchyUpsertRequest req){requireUser();return requireHierarchy().upsert(req.projectId(),req.sourceTurnId(),req.tier(),req.key(),req.summary(),req.salience(),req.tags());}
 @PostMapping("/memory/hierarchy/{id}/promote") public HierarchicalMemory promoteHierarchy(@PathVariable String id,@RequestBody PromoteRequest req){requireUser();return requireHierarchy().promote(id,req.targetTier());}
 @PostMapping("/memory/hierarchy/{id}/pin") public HierarchicalMemory pinHierarchy(@PathVariable String id,@RequestParam(defaultValue="true") boolean pinned){requireUser();return requireHierarchy().togglePin(id,pinned);}
 @GetMapping("/memory/vault/export") public Object exportVault(@RequestParam(required=false) String projectId,@RequestParam(defaultValue="markdown") String format){requireUser();String body="jsonld".equalsIgnoreCase(format)?requireHierarchy().exportJsonLd(projectId):requireHierarchy().exportObsidianVault(projectId);return Map.of("format",format,"content",body);}
 @PostMapping("/memory/vault/import") public Object importVault(@RequestBody VaultImportRequest req){requireUser();return requireHierarchy().importObsidianVault(req.projectId(),req.vaultMarkdown());}
 @GetMapping("/memory/graph") public Object projectGraph(@RequestParam String projectId)throws Exception{return service.graph(projectId);}
 @GetMapping("/memory/search") public Object projectSearch(@RequestParam String projectId,@RequestParam String q)throws Exception{return service.search(projectId,q);}
 @PostMapping("/memory/resolve-conflict")
 public Object resolveConflict(@RequestBody JsonNode input)throws Exception {
  // No Jackson enum ordinals or float-to-int coercion for an explicit destructive choice.
  if (!input.path("winnerVersion").isInt() || !input.path("loserVersion").isInt()
      || !input.path("resolution").isTextual() || input.hasNonNull("note") && !input.path("note").isTextual())
   throw new IllegalArgumentException("请提供双方整数版本和明确的裁决方式");
  MemoryService.Resolution resolution;
  try { resolution=MemoryService.Resolution.valueOf(input.path("resolution").textValue()); }
  catch(IllegalArgumentException invalid) { throw new IllegalArgumentException("无效裁决类型"); }
  return service.resolveConflict(new MemoryService.ResolveConflict(input.path("projectId").textValue(),
      input.path("winnerItemId").textValue(),input.path("winnerVersion").intValue(),
      input.path("loserItemId").textValue(),input.path("loserVersion").intValue(),resolution,input.path("note").textValue()));
 }
 @ExceptionHandler(org.springframework.http.converter.HttpMessageNotReadableException.class)
 public ResponseEntity<?> malformed(){return ResponseEntity.badRequest().body(Map.of("message","无效请求或裁决类型"));}
 // Constructor moved above alongside MemoryHierarchyService.
 @GetMapping({CODING, PROJECT}) public Object list(@PathVariable String projectId)throws Exception{return service.list(projectId);}
 @GetMapping({CODING + "/candidates", PROJECT + "/candidates"}) public Object candidates(@PathVariable String projectId)throws Exception{return service.candidates(projectId);}
 @PostMapping({CODING + "/candidates/{id}/decision", PROJECT + "/candidates/{id}/decision"}) public Object decide(@PathVariable String projectId,@PathVariable String id,@RequestBody MemoryService.CandidateDecision input)throws Exception{return service.decideCandidate(projectId,id,input);}
 @GetMapping({CODING + "/search", PROJECT + "/search"}) public Object search(@PathVariable String projectId,@RequestParam String q)throws Exception{return service.search(projectId,q);}
 @GetMapping({CODING + "/graph", PROJECT + "/graph"}) public Object graph(@PathVariable String projectId)throws Exception{return service.graph(projectId);}
 @PostMapping({CODING + "/consolidate", PROJECT + "/consolidate"}) public Object consolidate(@PathVariable String projectId,@RequestBody MemoryService.Consolidate input)throws Exception{return service.consolidate(projectId,input);}
 @PostMapping({CODING, PROJECT}) public Object create(@PathVariable String projectId,@RequestBody MemoryService.Create input)throws Exception{return MemoryService.publicItem(service.create(projectId,input));}
 @PutMapping({CODING + "/{id}", PROJECT + "/{id}"}) public Object update(@PathVariable String projectId,@PathVariable String id,@RequestBody MemoryService.Update input)throws Exception{return MemoryService.publicItem(service.update(projectId,id,input));}
 @DeleteMapping({CODING + "/{id}", PROJECT + "/{id}"}) public Object forget(@PathVariable String projectId,@PathVariable String id,@RequestParam int version)throws Exception{return service.forget(projectId,id,version);}
 @PutMapping({CODING + "/settings", PROJECT + "/settings"}) public Object settings(@PathVariable String projectId,@RequestBody MemoryService.Settings input)throws Exception{return service.settings(projectId,input);}
 @ExceptionHandler(MemoryService.ConsolidationUnauthorizedException.class) public ResponseEntity<?> unauthenticated(MemoryService.ConsolidationUnauthorizedException e){return ResponseEntity.status(401).body(Map.of("message",e.getMessage()));}
 @ExceptionHandler(MemoryService.ConsolidationNotFoundException.class) public ResponseEntity<?> notFound(MemoryService.ConsolidationNotFoundException e){return ResponseEntity.status(404).body(Map.of("message",e.getMessage()));}
 @ExceptionHandler(IllegalArgumentException.class) public ResponseEntity<?> invalid(IllegalArgumentException e){return ResponseEntity.badRequest().body(Map.of("message",e.getMessage()));}
 @ExceptionHandler(IllegalStateException.class) public ResponseEntity<?> conflict(IllegalStateException e){return ResponseEntity.status(409).body(Map.of("message",e.getMessage()));}
 @ExceptionHandler(Exception.class) public ResponseEntity<?> unavailable(Exception e){return ResponseEntity.status(503).body(Map.of("message","项目记忆暂不可用，请刷新后重试"));}
}
