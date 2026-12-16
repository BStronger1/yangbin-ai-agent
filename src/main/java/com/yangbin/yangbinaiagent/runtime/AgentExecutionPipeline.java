package com.yangbin.yangbinaiagent.runtime;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.function.Supplier;
import static com.yangbin.yangbinaiagent.runtime.AgentRuntimeEvent.*;

@Service
public class AgentExecutionPipeline {
    public record InterceptorInfo(String id, int order) {}
    public record Result<T>(PipelineDecision decision, T value) {}
    private final AgentEventBus bus;
    private final List<ExecutionInterceptor> chain;

    @Autowired
    public AgentExecutionPipeline(AgentEventBus bus, List<ExecutionInterceptor> extensions,
                                  Optional<SecurityPolicyHookInterceptor.Policy> policy) {
        this.bus = Objects.requireNonNull(bus);
        var all = new ArrayList<ExecutionInterceptor>();
        all.add(new TraceCorrelationInterceptor());
        all.add(new SecurityPolicyHookInterceptor(policy.orElse(ctx -> PipelineDecision.ALLOW)));
        all.add(new TelemetryAuditInterceptor());
        all.addAll(extensions);
        var ids = new HashSet<String>();
        for (var interceptor : all) {
            if (!interceptor.id().matches("[a-zA-Z][a-zA-Z0-9._-]{0,63}") || !ids.add(interceptor.id()))
                throw new IllegalArgumentException("Invalid or duplicate interceptor ID");
        }
        all.sort(Comparator.comparingInt(ExecutionInterceptor::order).thenComparing(ExecutionInterceptor::id));
        this.chain = List.copyOf(all);
    }
    public AgentExecutionPipeline(AgentEventBus bus, List<ExecutionInterceptor> extensions) {
        this(bus, extensions, Optional.empty());
    }
    public List<InterceptorInfo> interceptors() {
        return chain.stream().map(i -> new InterceptorInfo(i.id(), i.order())).toList();
    }

    /** Only entered hooks unwind. A decision is not an exception; failures retain their original identity. */
    public <T> Result<T> execute(PipelineContext ctx, Supplier<T> action) {
        Objects.requireNonNull(action);
        ctx.start(bus);
        int entered = 0;
        T value = null;
        PipelineDecision decision = PipelineDecision.ALLOW;
        Throwable failure = null;
        try {
            for (var interceptor : chain) {
                entered++;
                decision = Objects.requireNonNull(interceptor.before(ctx));
                ctx.publish(EventType.INTERCEPTOR_BEFORE, Map.of("order", interceptor.order()));
                if (decision.kind() != PipelineDecision.Kind.ALLOW) {
                    boolean blocked = decision.kind() == PipelineDecision.Kind.BLOCK;
                    ctx.status(blocked ? Status.BLOCKED : Status.SHORT_CIRCUITED);
                    ctx.publish(blocked ? EventType.BLOCK : EventType.SHORT_CIRCUIT, Map.of("order", interceptor.order()));
                    break;
                }
            }
            if (decision.kind() == PipelineDecision.Kind.ALLOW) {
                ctx.publish(EventType.ACTION_START, Map.of());
                value = action.get();
                ctx.status(Status.SUCCEEDED);
                ctx.publish(EventType.ACTION_END, Map.of());
            }
        } catch (RuntimeException | Error ex) {
            failure = ex;
            ctx.status(Status.FAILED);
            ctx.publish(EventType.PIPELINE_ERROR, Map.of());
        }
        while (entered > 0) {
            var interceptor = chain.get(--entered);
            try {
                ctx.publish(failure == null ? EventType.INTERCEPTOR_AFTER : EventType.INTERCEPTOR_ERROR,
                        Map.of("order", interceptor.order()));
                if (failure == null) interceptor.after(ctx); else interceptor.onError(ctx, failure);
            } catch (RuntimeException | Error ex) {
                if (failure == null) {
                    failure = ex;
                    ctx.status(Status.FAILED);
                    ctx.publish(EventType.PIPELINE_ERROR, Map.of());
                } else if (failure != ex) failure.addSuppressed(ex);
            }
        }
        if (failure instanceof RuntimeException ex) throw ex;
        if (failure instanceof Error error) throw error;
        return new Result<>(decision, value);
    }
}
