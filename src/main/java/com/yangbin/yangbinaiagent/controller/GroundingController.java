package com.yangbin.yangbinaiagent.controller;

import com.yangbin.yangbinaiagent.rag.CitationVerifier.EvidenceChunk;
import com.yangbin.yangbinaiagent.rag.ClaimGroundingVerifier;
import com.yangbin.yangbinaiagent.runtime.AgentEventBus;
import com.yangbin.yangbinaiagent.runtime.AgentRuntimeEvent;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/ai/rag")
public class GroundingController {
    public record Request(String answer, List<EvidenceChunk> chunks) {}
    private final ClaimGroundingVerifier verifier;
    private final AgentEventBus events;

    public GroundingController(ClaimGroundingVerifier verifier, AgentEventBus events) {
        this.verifier = verifier;
        this.events = events;
    }

    @PostMapping("/verify-claims")
    public ResponseEntity<ClaimGroundingVerifier.Report> verifyClaims(@RequestBody(required = false) Request request) {
        UserContext.User user;
        try { user = UserContext.current(); }
        catch (IllegalStateException unauthenticated) { return ResponseEntity.status(401).build(); }
        if (request == null || request.answer() == null || request.answer().isBlank() || request.chunks() == null)
            return ResponseEntity.badRequest().build();
        if (request.answer().length() > 8192 || request.chunks().size() > 64) return ResponseEntity.status(413).build();
        int remaining = 65536;
        for (var chunk : request.chunks()) {
            if (chunk == null || chunk.content() == null) return ResponseEntity.badRequest().build();
            remaining -= chunk.content().length();
            if (remaining < 0 || (chunk.id() != null && chunk.id().length() > 128)
                    || (chunk.source() != null && chunk.source().length() > 512)) return ResponseEntity.status(413).build();
        }
        ClaimGroundingVerifier.Report report;
        try { report = verifier.verify(request.answer(), request.chunks()); }
        catch (IllegalArgumentException limit) { return ResponseEntity.status(413).build(); }
        events.publish(new AgentRuntimeEvent(null, null, null, user.id(), AgentRuntimeEvent.Workspace.WORK,
                AgentRuntimeEvent.Stage.EXECUTION, AgentRuntimeEvent.EventType.CLAIM_GROUNDING_VERIFIED,
                AgentRuntimeEvent.Status.SUCCEEDED, System.currentTimeMillis(), Map.of(
                "durationMs", report.durationMs(), "chunkCount", request.chunks().size(),
                "spanCount", report.claims().size(), "hitCount", report.counts().get(ClaimGroundingVerifier.Status.SUPPORTED))));
        return ResponseEntity.ok(report);
    }
}
