package com.yangbin.yangbinaiagent.graph;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/**
 * Fail-closed calibrated neural speculative cascade risk estimator loaded from
 * offline-exported PyTorch weights (dual_graph_cascade_gate.json).
 */
@Component
public class DualGraphCascadeGate {
    public static final int FEATURE_DIM = 12;

    public record Bundle(
            String schemaVersion,
            List<String> featureNames,
            double threshold,
            double temperature,
            List<List<Double>> w1,
            List<Double> b1,
            List<Double> w2,
            double b2
    ) {}

    public record GateDecision(
            boolean loaded,
            double pFail,
            double threshold,
            boolean shouldEscalate,
            String reason
    ) {}

    private static final ObjectMapper JSON = new ObjectMapper();
    private final Bundle bundle;

    @Autowired
    public DualGraphCascadeGate(@Value("${app.dual-graph.cascade-gate-path:tools/dual_graph_cascade_gate.json}") String gatePath) {
        this.bundle = tryLoad(gatePath);
    }

    public DualGraphCascadeGate(Bundle bundle) {
        this.bundle = bundle;
    }

    public boolean isLoaded() {
        return bundle != null && bundle.w1() != null && !bundle.w1().isEmpty();
    }

    public GateDecision score(double[] features) {
        if (!isLoaded()) {
            return new GateDecision(false, 1.0, 1.0, true, "gate_weights_unavailable_fail_closed");
        }
        if (features == null || features.length != FEATURE_DIM) {
            return new GateDecision(true, 1.0, bundle.threshold(), true, "invalid_feature_dim_fail_closed");
        }
        for (double v : features) {
            if (!Double.isFinite(v)) {
                return new GateDecision(true, 1.0, bundle.threshold(), true, "non_finite_feature_fail_closed");
            }
        }
        int hidden = bundle.w1().size();
        double logit = bundle.b2();
        for (int h = 0; h < hidden; h++) {
            List<Double> row = bundle.w1().get(h);
            if (row == null || row.size() != FEATURE_DIM) {
                return new GateDecision(true, 1.0, bundle.threshold(), true, "corrupt_weights_fail_closed");
            }
            double acc = bundle.b1().get(h);
            for (int j = 0; j < FEATURE_DIM; j++) {
                acc += row.get(j) * features[j];
            }
            logit += Math.tanh(acc) * bundle.w2().get(h);
        }
        double temp = Math.max(0.25, Math.min(4.0, bundle.temperature()));
        double scaled = logit / temp;
        double pFail = 1.0 / (1.0 + Math.exp(-scaled));
        if (!Double.isFinite(pFail)) {
            return new GateDecision(true, 1.0, bundle.threshold(), true, "non_finite_prob_fail_closed");
        }
        boolean esc = pFail >= bundle.threshold();
        return new GateDecision(true, pFail, bundle.threshold(), esc, esc ? "neural_risk_exceeds_threshold" : "neural_risk_accepted");
    }

    public static Bundle tryLoad(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return null;
        }
        for (Path candidate : List.of(Path.of(rawPath), Path.of("worktrees/yangbin-repair-pairs").resolve(rawPath))) {
            if (Files.isRegularFile(candidate)) {
                try {
                    return JSON.readValue(Files.readString(candidate), Bundle.class);
                } catch (IOException ignored) {
                    return null;
                }
            }
        }
        return null;
    }

    public static double[] buildFeatures(
            String tier,
            double routerConfidence,
            boolean requireJson,
            boolean jsonInvalid,
            boolean incomplete,
            int evidenceCount,
            double faithfulnessScore,
            boolean citationTampered,
            boolean graphConflict,
            int queryChars,
            boolean codeOrMath
    ) {
        String t = Objects.requireNonNullElse(tier, "").toLowerCase();
        return new double[]{
                "local".equals(t) || t.contains("4b") ? 1.0 : 0.0,
                "flash".equals(t) ? 1.0 : 0.0,
                clamp01(routerConfidence),
                requireJson ? 1.0 : 0.0,
                jsonInvalid ? 1.0 : 0.0,
                incomplete ? 1.0 : 0.0,
                Math.min(1.0, Math.max(0, evidenceCount) / 10.0),
                clamp01(faithfulnessScore),
                citationTampered ? 1.0 : 0.0,
                graphConflict ? 1.0 : 0.0,
                Math.min(1.0, Math.max(0, queryChars) / 350.0),
                codeOrMath ? 1.0 : 0.0
        };
    }

    private static double clamp01(double v) {
        if (!Double.isFinite(v)) {
            return Double.NaN; // preserve NaN so fail-closed detector triggers
        }
        return Math.max(0.0, Math.min(1.0, v));
    }
}
