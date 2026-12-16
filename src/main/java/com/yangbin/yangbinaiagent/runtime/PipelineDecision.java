package com.yangbin.yangbinaiagent.runtime;

import java.util.Objects;

/** Payloads, free-form reasons and error codes stay inside the calling process, never in telemetry. */
public record PipelineDecision(Kind kind, String reason, Object payload, String errorCode) {
    public enum Kind { ALLOW, SHORT_CIRCUIT, BLOCK }
    public static final PipelineDecision ALLOW = new PipelineDecision(Kind.ALLOW, null, null, null);
    public PipelineDecision {
        Objects.requireNonNull(kind);
        if (kind != Kind.ALLOW && (reason == null || reason.isBlank())) throw new IllegalArgumentException("Missing reason");
        if (kind == Kind.BLOCK && (errorCode == null || errorCode.isBlank())) throw new IllegalArgumentException("Missing error code");
    }
    public static PipelineDecision shortCircuit(String reason, Object payload) {
        return new PipelineDecision(Kind.SHORT_CIRCUIT, reason, payload, null);
    }
    public static PipelineDecision block(String reason, String errorCode) {
        return new PipelineDecision(Kind.BLOCK, reason, null, errorCode);
    }
}
