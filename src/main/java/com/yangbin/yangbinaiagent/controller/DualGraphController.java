package com.yangbin.yangbinaiagent.controller;

import com.yangbin.yangbinaiagent.graph.CapabilityGraphService;
import com.yangbin.yangbinaiagent.graph.DualGraphOrchestratorService;
import com.yangbin.yangbinaiagent.graph.DualGraphSnapshot;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/ai/dual-graph")
public class DualGraphController {
    public record PlanRequest(String intent, String budgetTier, String capabilityHint) {}

    private final CapabilityGraphService capabilityService;
    private final DualGraphOrchestratorService orchestrator;

    public DualGraphController(CapabilityGraphService capabilityService, DualGraphOrchestratorService orchestrator) {
        this.capabilityService = capabilityService;
        this.orchestrator = orchestrator;
    }

    @GetMapping("/capability")
    public ResponseEntity<CapabilityGraphService.CapabilityGraphSummary> capability() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(capabilityService.summaryForCurrentOwner());
    }

    @GetMapping("/summary")
    public ResponseEntity<DualGraphSnapshot> summary(@RequestParam(required = false, defaultValue = "default") String projectId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(orchestrator.summary(projectId, List.of()));
    }

    @PostMapping("/plan")
    public ResponseEntity<CapabilityGraphService.PlanRecommendation> plan(@RequestBody(required = false) PlanRequest req) {
        String intent = req != null ? req.intent() : "rag_qa";
        String budgetTier = req != null ? req.budgetTier() : "balanced";
        String capHint = req != null ? req.capabilityHint() : null;
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(orchestrator.plan(intent, budgetTier, capHint));
    }

    @PostMapping("/flywheel/sync")
    public ResponseEntity<DualGraphOrchestratorService.FlywheelSyncResult> flywheelSync(
            @RequestBody(required = false) List<DualGraphOrchestratorService.FlywheelPairInput> pairs) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(orchestrator.flywheelSync(pairs));
    }

    @ExceptionHandler(CapabilityGraphService.DualGraphUnauthorizedException.class)
    public ResponseEntity<Map<String, String>> unauthorized(CapabilityGraphService.DualGraphUnauthorizedException e) {
        return ResponseEntity.status(401).body(Map.of("message", e.getMessage()));
    }
}
