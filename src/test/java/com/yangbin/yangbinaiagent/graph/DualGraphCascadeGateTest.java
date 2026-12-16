package com.yangbin.yangbinaiagent.graph;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class DualGraphCascadeGateTest {
    @Test
    void loadsExportedWeightsAndAppliesRiskAndFailClosedChecks() {
        DualGraphCascadeGate gate = new DualGraphCascadeGate("tools/dual_graph_cascade_gate.json");
        assertTrue(gate.isLoaded(), "Exported weight file dual_graph_cascade_gate.json must load cleanly");

        double[] safeLocal = DualGraphCascadeGate.buildFeatures(
                "local", 0.94, false, false, false, 6, 0.96, false, false, 90, false
        );
        DualGraphCascadeGate.GateDecision safeDec = gate.score(safeLocal);
        assertTrue(safeDec.loaded());
        assertFalse(safeDec.shouldEscalate(), "Clean high-confidence grounded local draft should not escalate");

        double[] riskyDraft = DualGraphCascadeGate.buildFeatures(
                "local", 0.42, true, true, false, 1, 0.45, true, true, 260, true
        );
        DualGraphCascadeGate.GateDecision riskyDec = gate.score(riskyDraft);
        assertTrue(riskyDec.shouldEscalate(), "Tampered/conflicting low-faithfulness draft must escalate");
        assertGreater(riskyDec.pFail(), safeDec.pFail());

        // Fail-closed on NaN / wrong dim / missing bundle
        double[] nanFeat = new double[DualGraphCascadeGate.FEATURE_DIM];
        nanFeat[2] = Double.NaN;
        assertTrue(gate.score(nanFeat).shouldEscalate());
        assertTrue(gate.score(new double[]{1.0}).shouldEscalate());
        DualGraphCascadeGate unloaded = new DualGraphCascadeGate((DualGraphCascadeGate.Bundle) null);
        assertTrue(unloaded.score(safeLocal).shouldEscalate());
        assertTrue(Path.of("tools/dual_graph_cascade_gate.json").toFile().exists());
    }

    private static void assertGreater(double a, double b) {
        assertTrue(a > b, () -> "Expected " + a + " > " + b);
    }
}
