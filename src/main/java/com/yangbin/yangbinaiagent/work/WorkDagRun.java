package com.yangbin.yangbinaiagent.work;

import com.yangbin.yangbinaiagent.rag.CitationVerifier;
import java.util.List;

/** Owner-private checkpoint and HTTP snapshot. Raw text is never copied into operational traces. */
public record WorkDagRun(String runId, String requestId, String ownerId, String prompt, WorkDagPlan plan,
                         String status, List<NodeSnapshot> nodes, long startedAt, long durationMs,
                         long serialDurationMs, CitationVerifier.Report verification,
                         CitationVerifier.Report initialVerification, boolean revisionTriggered,
                         String result, List<CitationVerifier.EvidenceChunk> evidence, int activeNodeCount, long seq,
                         String pausedNodeId, List<Review> reviews) {
    public record Review(String nodeId, boolean approved, boolean edited, String decisionNote, long timestampMs) {}
    public WorkDagRun {
        nodes = List.copyOf(nodes);
        evidence = evidence == null ? List.of() : List.copyOf(evidence);
        reviews = reviews == null ? List.of() : List.copyOf(reviews);
    }
    public WorkDagRun(String runId, String requestId, String ownerId, String prompt, WorkDagPlan plan,
                      String status, List<NodeSnapshot> nodes, long startedAt, long durationMs,
                      long serialDurationMs, CitationVerifier.Report verification,
                      CitationVerifier.Report initialVerification, boolean revisionTriggered,
                      String result, List<CitationVerifier.EvidenceChunk> evidence, int activeNodeCount, long seq) {
        this(runId, requestId, ownerId, prompt, plan, status, nodes, startedAt, durationMs, serialDurationMs,
                verification, initialVerification, revisionTriggered, result, evidence, activeNodeCount, seq, null, List.of());
    }
    /** Source compatibility for pre-streaming snapshots; missing JSON seq also restores as zero. */
    public WorkDagRun(String runId, String requestId, String ownerId, String prompt, WorkDagPlan plan,
                      String status, List<NodeSnapshot> nodes, long startedAt, long durationMs,
                      long serialDurationMs, CitationVerifier.Report verification,
                      CitationVerifier.Report initialVerification, boolean revisionTriggered,
                      String result, List<CitationVerifier.EvidenceChunk> evidence, int activeNodeCount) {
        this(runId, requestId, ownerId, prompt, plan, status, nodes, startedAt, durationMs, serialDurationMs,
                verification, initialVerification, revisionTriggered, result, evidence, activeNodeCount, 0);
    }
    public record NodeSnapshot(String id, String role, List<String> dependsOn, String status,
                               long startedAt, long durationMs, int attempts, String output, String error,
                               List<CitationVerifier.EvidenceChunk> evidence) {
        public NodeSnapshot { dependsOn = List.copyOf(dependsOn); evidence = evidence == null ? List.of() : List.copyOf(evidence); }
    }
}
