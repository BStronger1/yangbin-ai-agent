package com.yangbin.yangbinaiagent.runtime;

import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;
import static com.yangbin.yangbinaiagent.runtime.AgentRuntimeEvent.*;

public final class TelemetryAuditInterceptor implements ExecutionInterceptor {
    @Override public String id() { return "telemetry-audit"; }
    @Override public int order() { return 90; }
    @Override public PipelineDecision before(PipelineContext ctx) {
        ctx.startTimer();
        return PipelineDecision.ALLOW;
    }
    @Override public void after(PipelineContext ctx) {
        ctx.publish(Stage.TELEMETRY, EventType.TELEMETRY, ctx.status(), Map.of("durationMs", ctx.elapsedMs()));
    }
    @Override public void onError(PipelineContext ctx, Throwable error) {
        Failure category = error instanceof IllegalArgumentException ? Failure.VALIDATION
                : error instanceof TimeoutException || error.getCause() instanceof TimeoutException ? Failure.TIMEOUT
                : error instanceof CancellationException ? Failure.CANCELLED : Failure.INTERNAL;
        ctx.publish(Stage.TELEMETRY, EventType.TELEMETRY, Status.FAILED,
                Map.of("durationMs", ctx.elapsedMs(), "failure", category));
    }
}
