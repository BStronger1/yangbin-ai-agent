package com.yangbin.yangbinaiagent.graph;

import java.util.Map;

/**
 * Node in the heterogeneous Capability Graph: TaskIntent | AtomicCapability | StrategyTool | ModelTier.
 */
public record CapabilityGraphNode(
        String nodeId,
        String nodeType,
        String label,
        Map<String, Object> metadata
) {}
