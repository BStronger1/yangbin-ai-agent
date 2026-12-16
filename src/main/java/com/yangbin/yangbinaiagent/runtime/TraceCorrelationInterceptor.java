package com.yangbin.yangbinaiagent.runtime;

import java.util.Map;
import static com.yangbin.yangbinaiagent.runtime.AgentRuntimeEvent.EventType.*;

public final class TraceCorrelationInterceptor implements ExecutionInterceptor {
    @Override public String id() { return "trace-correlation"; }
    @Override public int order() { return 10; }
    @Override public PipelineDecision before(PipelineContext ctx) {
        ctx.bind(); // IDs have been validated at context construction, before any event can escape.
        ctx.publish(PIPELINE_START, Map.of());
        return PipelineDecision.ALLOW;
    }
    @Override public void after(PipelineContext ctx) {
        try { ctx.publish(PIPELINE_END, Map.of()); }
        finally { ctx.restore(); }
    }
    @Override public void onError(PipelineContext ctx, Throwable error) { after(ctx); }
}
