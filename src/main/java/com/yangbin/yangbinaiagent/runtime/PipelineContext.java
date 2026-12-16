package com.yangbin.yangbinaiagent.runtime;

import com.yangbin.yangbinaiagent.security.UserContext;
import org.slf4j.MDC;

import java.util.Map;
import java.util.Objects;

import static com.yangbin.yangbinaiagent.runtime.AgentRuntimeEvent.*;

/** One invocation only. In particular there is no prompt, model object or arbitrary request map here. */
public final class PipelineContext {
    private final String ownerId, requestId, traceId;
    private final Workspace workspace;
    private final Stage stage;
    private AgentEventBus bus;
    private Status status = Status.RUNNING;
    private long telemetryStart;
    private String previousRequest, previousTrace;

    public PipelineContext(String ownerId, String requestId, String traceId, Workspace workspace, Stage stage) {
        if (!UserContext.validId(ownerId)) throw new IllegalArgumentException("Invalid pipeline owner");
        this.ownerId = ownerId;
        this.requestId = correlation(requestId, null);
        this.traceId = correlation(traceId, this.requestId);
        this.workspace = Objects.requireNonNull(workspace);
        this.stage = Objects.requireNonNull(stage);
    }
    public String ownerId() { return ownerId; }
    public String requestId() { return requestId; }
    public String traceId() { return traceId; }
    public Workspace workspace() { return workspace; }
    public Stage stage() { return stage; }
    public Status status() { return status; }

    synchronized void start(AgentEventBus bus) {
        if (this.bus != null) throw new IllegalStateException("Pipeline context already used");
        this.bus = bus;
    }
    void status(Status value) { status = value; }
    void startTimer() { telemetryStart = System.nanoTime(); }
    long elapsedMs() { return (System.nanoTime() - telemetryStart) / 1_000_000; }
    void bind() {
        previousRequest = MDC.get("requestId"); previousTrace = MDC.get("traceId");
        MDC.put("requestId", requestId); MDC.put("traceId", traceId);
    }
    void restore() {
        if (previousRequest == null) MDC.remove("requestId"); else MDC.put("requestId", previousRequest);
        if (previousTrace == null) MDC.remove("traceId"); else MDC.put("traceId", previousTrace);
    }
    public void publish(EventType type, Map<String,Object> metrics) { publish(stage, type, status, metrics); }
    void publish(Stage eventStage, EventType type, Status eventStatus, Map<String,Object> metrics) {
        bus.publish(new AgentRuntimeEvent(null, traceId, requestId, ownerId, workspace, eventStage, type,
                eventStatus, System.currentTimeMillis(), metrics));
    }
}
