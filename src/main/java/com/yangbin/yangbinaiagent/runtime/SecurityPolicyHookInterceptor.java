package com.yangbin.yangbinaiagent.runtime;

import java.util.Map;
import java.util.Objects;
import static com.yangbin.yangbinaiagent.runtime.AgentRuntimeEvent.*;

public final class SecurityPolicyHookInterceptor implements ExecutionInterceptor {
    @FunctionalInterface public interface Policy { PipelineDecision evaluate(PipelineContext ctx); }
    private final Policy policy;
    public SecurityPolicyHookInterceptor(Policy policy) { this.policy = Objects.requireNonNull(policy); }
    @Override public String id() { return "security-policy-hook"; }
    @Override public int order() { return 20; }
    @Override public PipelineDecision before(PipelineContext ctx) {
        var decision = Objects.requireNonNull(policy.evaluate(ctx));
        Status status = switch (decision.kind()) {
            case ALLOW -> Status.ALLOW;
            case BLOCK -> Status.BLOCKED;
            case SHORT_CIRCUIT -> Status.SHORT_CIRCUITED;
        };
        ctx.publish(Stage.SECURITY, EventType.SECURITY_AUDIT, status, Map.of("audited", true, "policy", decision.kind()));
        return decision;
    }
}
