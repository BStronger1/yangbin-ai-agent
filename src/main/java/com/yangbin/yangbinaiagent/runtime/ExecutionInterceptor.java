package com.yangbin.yangbinaiagent.runtime;

public interface ExecutionInterceptor {
    String id();
    int order();
    PipelineDecision before(PipelineContext ctx);
    default void after(PipelineContext ctx) {}
    default void onError(PipelineContext ctx, Throwable error) {}
}
