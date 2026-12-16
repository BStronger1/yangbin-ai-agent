package com.yangbin.yangbinaiagent.router;

import com.yangbin.yangbinaiagent.governance.ModelGovernance;
import com.yangbin.yangbinaiagent.governance.TaskTraceStore;
import com.yangbin.yangbinaiagent.models.ModelProfileService;
import com.yangbin.yangbinaiagent.models.PrivateChatModels;
import com.yangbin.yangbinaiagent.security.UserContext;
import com.yangbin.yangbinaiagent.runtime.AgentExecutionPipeline;
import com.yangbin.yangbinaiagent.runtime.AgentRuntimeEvent;
import com.yangbin.yangbinaiagent.runtime.PipelineContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import java.time.Clock;
import java.util.*;

/** A best-effort routing hint. Failures never prevent execution of the default model. */
@Service
public class SmartRouterService {
    private static final Logger log = LoggerFactory.getLogger(SmartRouterService.class);
    private final RouterProperties properties;
    private final SmartRouterClient client;
    private final PrivateChatModels privateModels;
    private final Clock clock;
    @Autowired(required = false) private ModelGovernance governance;
    @Autowired(required = false) private RouterFeedbackStore feedbackStore;
    public void setFeedbackStore(RouterFeedbackStore feedbackStore) { this.feedbackStore = feedbackStore; }
    public void setGovernance(ModelGovernance governance) { this.governance = governance; }
    @Autowired(required = false) private TaskTraceStore traceStore;
    public void setTraceStore(TaskTraceStore traceStore) { this.traceStore = traceStore; }
    private SpeculativeCascadeService cascadeService;
    @Autowired(required = false)
    public void setCascadeService(SpeculativeCascadeService cascadeService) { this.cascadeService = cascadeService; }
    private AgentExecutionPipeline pipeline;
    @Autowired(required = false)
    public void setPipeline(AgentExecutionPipeline pipeline) { this.pipeline = pipeline; }
    private final Object state = new Object();
    private int consecutiveFailures;
    private long openUntil;
    private long circuitGeneration;
    private boolean probeInFlight;
    private long totalDecisions, appliedCount, fallbackCount, shadowObservedCount, canaryAppliedCount;
    private double totalLatency;
    private final Map<String,Long> tierCounts = new TreeMap<>(), intentCounts = new TreeMap<>(), fallbackReasons = new TreeMap<>();
    private final Map<String,Long> multimodalTierCounts = new TreeMap<>();
    @Autowired
    public SmartRouterService(RouterProperties properties, SmartRouterClient client, PrivateChatModels privateModels) {
        this(properties, client, privateModels, Clock.systemUTC());
    }
    public SmartRouterService(RouterProperties properties, SmartRouterClient client, PrivateChatModels privateModels, Clock clock) {
        this.properties = properties; this.client = client; this.privateModels = privateModels; this.clock = clock;
    }
    public record RouteOutcome(ChatModel model, RouterDecision decision, ModelProfileService.Snapshot snapshot) {
        public RouteOutcome(ChatModel model, RouterDecision decision) { this(model, decision, null); }
    }
    public boolean isEnabled() { return properties.isEnabled(); }
    public boolean isMultimodalEnabled() { return isEnabled() && properties.isMultimodalEnabled(); }
    public boolean isShadowOnly() { return properties.isShadowOnly(); }
    public boolean isShadowOnlyForCurrentUser() { return properties.effectiveShadowOnly(currentUserId()); }
    public boolean isCanaryActiveForCurrentUser() { return isEnabled() && properties.isShadowOnly() && properties.isCanaryUser(currentUserId()); }
    public int canaryUserCount() { return properties.getCanaryUserIds().size(); }
    public String defaultBudgetMode() { return properties.getDefaultBudgetMode(); }
    private static String currentUserId() {
        try { return UserContext.current().id(); }
        catch (IllegalStateException absent) { return null; }
    }
    public RouteOutcome route(String promptText, String mode, String requestedBudgetMode, ChatModel defaultModel) {
        if (!isEnabled()) return new RouteOutcome(defaultModel, null);
        return routeWithPipeline(promptText, mode, requestedBudgetMode, null, defaultModel, false, null);
    }
    public RouteOutcome routeMultimodal(String promptText, String mode, String requestedBudgetMode,
            SmartRouterClient.MultimodalHint hint, ChatModel defaultModel) {
        if (!isMultimodalEnabled()) return new RouteOutcome(defaultModel, null);
        return routeWithPipeline(promptText, mode, requestedBudgetMode, hint, defaultModel, true, null);
    }
    /** The caller validates the original owner-scoped turn; this floor never bypasses routing guards. */
    public RouteOutcome routeMultimodalForRetry(String promptText, String mode, String requestedBudgetMode,
            SmartRouterClient.MultimodalHint hint, ChatModel defaultModel, String minimumTier) {
        if (!Set.of("mm_local_vlm", "mm_cloud_vlm").contains(Objects.toString(minimumTier, "")))
            throw new IllegalArgumentException("Invalid multimodal retry tier");
        if (!isMultimodalEnabled()) return new RouteOutcome(defaultModel, null);
        return routeWithPipeline(promptText, mode, requestedBudgetMode, hint, defaultModel, true, minimumTier);
    }
    private RouteOutcome routeWithPipeline(String promptText, String mode, String requestedBudgetMode,
            SmartRouterClient.MultimodalHint hint, ChatModel defaultModel, boolean multimodal, String minimumTier) {
        String owner = currentUserId();
        if (pipeline == null || owner == null)
            return routeInternal(promptText, requestedBudgetMode, hint, defaultModel, multimodal, minimumTier);
        var workspace = switch (Objects.toString(mode, "").toLowerCase(Locale.ROOT)) {
            case "work" -> AgentRuntimeEvent.Workspace.WORK;
            case "coding" -> AgentRuntimeEvent.Workspace.CODING;
            case "agent" -> AgentRuntimeEvent.Workspace.AGENT;
            default -> AgentRuntimeEvent.Workspace.CHAT;
        };
        String request = org.slf4j.MDC.get("requestId"), trace = org.slf4j.MDC.get("traceId");
        var ctx = new PipelineContext(owner, AgentRuntimeEvent.validCorrelationId(request) ? request : null,
                AgentRuntimeEvent.validCorrelationId(trace) ? trace : null, workspace, AgentRuntimeEvent.Stage.ROUTER);
        var result = pipeline.execute(ctx, () -> {
            var outcome = routeInternal(promptText, requestedBudgetMode, hint, defaultModel, multimodal, minimumTier);
            var decision = outcome.decision();
            ctx.publish(AgentRuntimeEvent.EventType.ROUTE_DECISION, Map.of("applied", decision.applied(),
                    "shadowOnly", decision.shadowOnly(), "multimodal", multimodal,
                    "fallback", decision.fallbackReason() != null, "latencyMs", decision.routerLatencyMs()));
            return outcome;
        });
        return switch (result.decision().kind()) {
            case ALLOW -> result.value();
            case BLOCK -> throw new IllegalStateException("Routing blocked by policy");
            case SHORT_CIRCUIT -> {
                if (!(result.decision().payload() instanceof RouteOutcome outcome))
                    throw new IllegalStateException("Invalid routing policy result");
                yield outcome;
            }
        };
    }
    private RouteOutcome routeInternal(String promptText, String requestedBudgetMode,
            SmartRouterClient.MultimodalHint hint, ChatModel defaultModel, boolean multimodal, String minimumTier) {
        String modality = multimodal ? "multimodal" : "text";
        long started = System.nanoTime();
        String userId = currentUserId();
        boolean effectiveShadow = properties.effectiveShadowOnly(userId);
        boolean canaryTurn = properties.isShadowOnly() && !effectiveShadow;
        String budget = requestedBudgetMode == null || requestedBudgetMode.isBlank()
                ? defaultBudgetMode() : RouterProperties.normalizeBudgetMode(requestedBudgetMode);
        long admission = admit();
        if (admission < 0) return finish(defaultModel, failed("circuit_open", budget, 0, effectiveShadow, modality), null, canaryTurn);
        SmartRouterClient.Response response;
        try {
            response = multimodal ? client.routeMultimodal(promptText, budget, hint) : client.route(promptText, budget);
            success(admission);
        } catch (SmartRouterClient.Failure ex) {
            failure(admission); return finish(defaultModel, failed(safeFailure(ex.reason()), budget, elapsed(started), effectiveShadow, modality), null, canaryTurn);
        } catch (Exception ex) {
            failure(admission); return finish(defaultModel, failed("network_error", budget, elapsed(started), effectiveShadow, modality), null, canaryTurn);
        }
        try {
            if ("abstain".equals(response.chosenModel()) || multimodal && ("abstain".equals(response.rawModel())
                    || "out_of_scope_or_unsafe".equals(response.intent())))
                return finish(defaultModel, decision(response, false, "router_abstain", effectiveShadow, modality), null, canaryTurn);
            if (effectiveShadow) return finish(defaultModel, decision(response, false, response.fallbackReason(), true, modality), null, false);
            if (minimumTier != null) {
                int minimumIndex = "mm_local_vlm".equals(minimumTier) ? 1 : 2;
                int chosenIndex = Math.max(minimumIndex, SmartRouterClient.MULTIMODAL_MODELS.indexOf(response.chosenModel()));
                String chosen = SmartRouterClient.MULTIMODAL_MODELS.get(chosenIndex);
                response = new SmartRouterClient.Response(response.intent(), response.rawModel(), chosen,
                        SmartRouterClient.tierFor(chosen), response.routeConfidence(), response.jointConfidence(),
                        response.routerLatencyMs(), response.budgetMode(), 0,
                        chosenIndex > SmartRouterClient.MULTIMODAL_MODELS.indexOf(response.rawModel()),
                        response.candidateProbs(), response.fallbackReason());
            }
            RouterProperties.Tier target = properties.getTiers().get(response.tier());
            if (target == null || !target.configured())
                return finish(defaultModel, decision(response, false, "tier_unconfigured", false, modality), null, canaryTurn);
            String provider = target.getModel().toLowerCase(Locale.ROOT).startsWith("deepseek") ? "deepseek" : "openai-compatible";
            var configured = new ModelProfileService.Snapshot("router-" + response.tier(), "Smart router / " + response.tier(),
                    provider, target.getBaseUrl(), target.getModel(), "openai-completions");
            // The injected factory applies ModelGovernance, redacts secrets, disables retries and redirects,
            // and permits administrator configured local OpenAI-compatible endpoints.
            ChatModel selected = privateModels.create(new ModelProfileService.Resolved(configured,
                    target.getApiKey().isBlank() ? "router-local-no-key" : target.getApiKey(), true));
            if (selected == null) throw new IllegalStateException();
            var display = new ModelProfileService.Snapshot(configured.profileId(), configured.name(), configured.provider(),
                    "", configured.model(), configured.api(), configured.reasoningEffort());
            return finish(selected, decision(response, true, response.fallbackReason(), false, modality), display, canaryTurn);
        } catch (Exception ex) {
            return finish(defaultModel, decision(response, false, "tier_unconfigured", false, modality), null, canaryTurn);
        }
    }
    private long admit() {
        synchronized (state) {
            if (openUntil == 0) return circuitGeneration;
            if (clock.millis() < openUntil || probeInFlight) return -1;
            probeInFlight = true;
            return circuitGeneration;
        }
    }
    private void success(long admission) {
        synchronized (state) {
            if (admission != circuitGeneration) return;
            consecutiveFailures = 0; openUntil = 0; probeInFlight = false;
        }
    }
    private void failure(long admission) {
        synchronized (state) {
            if (admission != circuitGeneration) return;
            consecutiveFailures++;
            if (probeInFlight || consecutiveFailures >= properties.getCircuitFailureThreshold()) {
                openUntil = clock.millis() + properties.getCircuitCooldownMs();
                circuitGeneration++;
            }
            probeInFlight = false;
        }
    }
    private RouterDecision failed(String reason, String budget, double latency, boolean effectiveShadow, String modality) {
        return new RouterDecision(true, false, effectiveShadow, null, null, null, null,
                0, 0, 0, latency, budget, 0, reason, false, Map.of(), modality);
    }
    private RouterDecision decision(SmartRouterClient.Response response, boolean applied, String reason, boolean effectiveShadow, String modality) {
        return new RouterDecision(true, applied, effectiveShadow, response.intent(), response.rawModel(), response.chosenModel(),
                response.tier(), response.routeConfidence(), response.routeConfidence(), response.jointConfidence(),
                response.routerLatencyMs(), response.budgetMode(), response.estimatedSavingPct(), reason,
                response.promoted(), response.candidateProbs(), modality);
    }
    private static String safeFailure(String reason) {
        if (Set.of("timeout", "network_error", "invalid_response", "invalid_schema").contains(Objects.toString(reason, ""))) return reason;
        return reason != null && reason.matches("http_status_[1-5][0-9]{2}") ? reason : "network_error";
    }
    private RouteOutcome finish(ChatModel model, RouterDecision decision, ModelProfileService.Snapshot snapshot, boolean canaryTurn) {
        if (traceStore != null && decision != null) {
            try {
                Map<String,Object> meta = new LinkedHashMap<>();
                meta.put("tier", decision.tier()); meta.put("intent", decision.intent());
                meta.put("modality", decision.routingModality());
                meta.put("confidence", decision.confidence());
                meta.put("latencyMs", decision.routerLatencyMs()); meta.put("shadowOnly", decision.shadowOnly());
                meta.put("applied", decision.applied()); meta.put("fallback", decision.fallbackReason() != null);
                traceStore.recordSpan(currentUserId(), org.slf4j.MDC.get("requestId"), "router", "routing", "SUCCEEDED",
                        Math.round(decision.routerLatencyMs()), meta);
            } catch (RuntimeException ignored) { /* Optional tracing never blocks routing. */ }
        }
        if (governance != null && decision != null && Double.isFinite(decision.routerLatencyMs()) && decision.routerLatencyMs() > 0) {
            governance.recordRouterLatency(org.slf4j.MDC.get("requestId"), decision.routerLatencyMs());
        }
        synchronized (state) {
            totalDecisions++; totalLatency += decision.routerLatencyMs();
            if (decision.applied()) {
                appliedCount++;
                if (canaryTurn) canaryAppliedCount++;
            }
            if (decision.shadowOnly() && (decision.fallbackReason() == null || "autoregressive_fallback".equals(decision.fallbackReason()))) {
                shadowObservedCount++;
            }
            if (decision.fallbackReason() != null && !"autoregressive_fallback".equals(decision.fallbackReason())) {
                fallbackCount++; fallbackReasons.merge(decision.fallbackReason(), 1L, Long::sum);
            }
            if (decision.tier() != null) tierCounts.merge(decision.tier(), 1L, Long::sum);
            if ("multimodal".equals(decision.routingModality()) && decision.tier() != null)
                multimodalTierCounts.merge(decision.tier(), 1L, Long::sum);
            if (decision.intent() != null) intentCounts.merge(decision.intent(), 1L, Long::sum);
        }
        log.info("event=router_decision modality={} intent={} chosen_model={} tier={} confidence={} router_latency_ms={} budget_mode={} applied={} shadow_only={} canary={} fallback_reason={}",
                decision.routingModality(), decision.intent(), decision.chosenModel(), decision.tier(), decision.confidence(), decision.routerLatencyMs(),
                decision.budgetMode(), decision.applied(), decision.shadowOnly(), canaryTurn, decision.fallbackReason());
        return new RouteOutcome(model, decision, snapshot);
    }
    private static double elapsed(long started) { return (System.nanoTime() - started) / 1_000_000.0; }
    public Map<String,Object> status() {
        boolean effectiveShadow = isShadowOnlyForCurrentUser();
        boolean canaryActive = isCanaryActiveForCurrentUser();
        synchronized (state) {
            Map<String,Object> result = new LinkedHashMap<>();
            result.put("enabled", isEnabled());
            result.put("multimodalEnabled", isMultimodalEnabled());
            result.put("cascade", cascadeService == null ? SpeculativeCascadeService.CascadeStats.disabled()
                    : cascadeService.currentUserStats());
            result.put("shadowOnly", effectiveShadow);
            result.put("globalShadowOnly", isShadowOnly());
            result.put("canaryActive", canaryActive);
            result.put("canaryUserCount", canaryUserCount());
            result.put("defaultBudgetMode", defaultBudgetMode()); result.put("budgetModes", RouterProperties.BUDGET_MODES);
            result.put("circuitOpen", openUntil != 0 && (clock.millis() < openUntil || probeInFlight));
            result.put("totalDecisions", totalDecisions); result.put("appliedCount", appliedCount);
            result.put("shadowObservedCount", shadowObservedCount); result.put("canaryAppliedCount", canaryAppliedCount);
            result.put("fallbackCount", fallbackCount);
            result.put("avgLatencyMs", totalDecisions == 0 ? 0.0 : totalLatency / totalDecisions);
            result.put("tierCounts", Map.copyOf(tierCounts)); result.put("intentCounts", Map.copyOf(intentCounts));
            result.put("multimodalTierCounts", Map.copyOf(multimodalTierCounts));
            result.put("fallbackReasons", Map.copyOf(fallbackReasons));
            if (feedbackStore != null && currentUserId() != null) result.putAll(feedbackStore.summary(currentUserId()));
            return Collections.unmodifiableMap(result);
        }
    }
}
