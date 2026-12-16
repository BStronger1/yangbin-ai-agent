package com.yangbin.yangbinaiagent.controller;

import com.yangbin.yangbinaiagent.runtime.AgentEventBus;
import com.yangbin.yangbinaiagent.runtime.AgentExecutionPipeline;
import com.yangbin.yangbinaiagent.security.UserContext;
import com.yangbin.yangbinaiagent.storage.AccountStorageRegistry;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

@RestController
@RequestMapping("/ai/architecture")
public class ArchitectureController {
    private final AgentExecutionPipeline pipeline;
    private final AgentEventBus events;
    private final AccountStorageRegistry storage;

    public ArchitectureController(AgentExecutionPipeline pipeline, AgentEventBus events, AccountStorageRegistry storage) {
        this.pipeline = pipeline;
        this.events = events;
        this.storage = storage;
    }

    // Extension IDs are supplied by plugins, not by the closed public diagnostics schema.
    private List<AgentExecutionPipeline.InterceptorInfo> publicInterceptors() {
        var builtins = Set.of("trace-correlation", "security-policy-hook", "telemetry-audit");
        var result = new ArrayList<AgentExecutionPipeline.InterceptorInfo>();
        for (var hook : pipeline.interceptors()) {
            result.add(builtins.contains(hook.id()) ? hook :
                    new AgentExecutionPipeline.InterceptorInfo("extension-" + result.size(), hook.order()));
        }
        return List.copyOf(result);
    }

    @GetMapping("/status")
    public ResponseEntity<Map<String,Object>> status() {
        String owner;
        try { owner = UserContext.current().id(); }
        catch (IllegalStateException absent) { throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authentication required"); }
        try {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of(
                    "schemaVersion", "yangbin-arch-v2",
                    "interceptors", publicInterceptors(),
                    "eventBus", events.stats(owner),
                    "storage", storage.health(owner),
                    "capabilities", Map.of("segmentedWal", true, "atomicCompaction", true, "hotSnapshot", true,
                            "fsync", storage.fsyncEnabled(), "maxSegmentBytes", storage.maxSegmentBytes(),
                            "eventBus", true, "eventsPerOwner", events.capacity(), "executionPipeline", true,
                            "securityPolicyHook", true, "distributed", false)));
        } catch (IllegalStateException unavailable) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Architecture status unavailable");
        }
    }
}
