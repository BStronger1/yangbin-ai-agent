package com.yangbin.yangbinaiagent.router;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.Map;

@JsonIgnoreProperties(ignoreUnknown = true)
public record RouterDecision(boolean enabled, boolean applied, boolean shadowOnly, String intent,
        String rawModel, String chosenModel, String tier, double confidence, double routeConfidence,
        double jointConfidence, double routerLatencyMs, String budgetMode, double estimatedSavingPct,
        String fallbackReason, boolean promoted, Map<String,Double> candidateProbs, String routingModality) {
    public RouterDecision {
        candidateProbs = candidateProbs == null ? Map.of() : Map.copyOf(candidateProbs);
        routingModality = "multimodal".equals(routingModality) ? "multimodal" : "text";
    }
    /** Historical conversation JSON and callers default to text routing. */
    public RouterDecision(boolean enabled, boolean applied, boolean shadowOnly, String intent,
            String rawModel, String chosenModel, String tier, double confidence, double routeConfidence,
            double jointConfidence, double routerLatencyMs, String budgetMode, double estimatedSavingPct,
            String fallbackReason, boolean promoted, Map<String,Double> candidateProbs) {
        this(enabled, applied, shadowOnly, intent, rawModel, chosenModel, tier, confidence, routeConfidence,
                jointConfidence, routerLatencyMs, budgetMode, estimatedSavingPct, fallbackReason, promoted, candidateProbs, "text");
    }
}
