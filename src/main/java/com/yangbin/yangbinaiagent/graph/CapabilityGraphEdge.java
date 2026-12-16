package com.yangbin.yangbinaiagent.graph;

/**
 * Calibrated directed edge in the Capability Graph carrying Beta success posterior and resource telemetry.
 */
public record CapabilityGraphEdge(
        String sourceId,
        String targetId,
        String relation,
        double successRate,
        double epistemicUncertainty,
        double p95Ms,
        double avgTokens,
        double avgUsd,
        int sampleCount
) {}
