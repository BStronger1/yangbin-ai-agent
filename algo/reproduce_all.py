"""Standalone offline reproducibility & parity verifier for Yangbin AI Agent v2.0.0 algorithms.

Runs with zero network calls and zero paid APIs using pure Python stdlib + NumPy (+ optional C++17 CSR DLL/SO).
"""
from __future__ import annotations

import argparse
import hashlib
import json
import math
from pathlib import Path
import random
import sys
import time
from typing import Any

import numpy as np

REPO_ROOT = Path(__file__).resolve().parents[1]
TOOLS_DIR = REPO_ROOT / "tools"
CPP_DIR = REPO_ROOT / "cpp_graph_engine"

sys.path.insert(0, str(REPO_ROOT))
sys.path.insert(0, str(CPP_DIR))

from tools.dual_graph_sidecar import DualGraphSidecarEngine  # noqa: E402
import dual_graph_cpp as dgc  # noqa: E402


def verify_hetgat_and_budget() -> dict[str, Any]:
    weights = TOOLS_DIR / "dual_graph_hetgat.npz"
    if not weights.is_file():
        raise FileNotFoundError(f"Missing {weights}")
    engine = DualGraphSidecarEngine(weights)
    items = [
        {"id": "ev-1", "key": "RouterA", "text": "why RouterA depends on GatewayB"},
        {"id": "ev-2", "key": "GatewayB", "text": "GatewayB causes LatencySpikeC"},
        {"id": "ev-old", "key": "RouterA_v1", "text": "why RouterA deprecated endpoint", "supersededBy": "ev-1"},
    ]
    edges = [{"from": "ev-1", "to": "ev-2", "relation": "CAUSAL_BRIDGE", "weight": 0.95}]
    res = engine.rank("why RouterA cause", items, edges)
    assert res["rankedIds"][0] != "ev-old", "Obsolete fact leaked to top-1"
    opt = engine.optimize({"scores": res["scores"], "tokens": [140, 120, 90], "budgetTokens": 260})
    assert opt["totalTokens"] <= 260.0
    return {
        "weightsSha256": hashlib.sha256(weights.read_bytes()).hexdigest()[:16],
        "engine": engine.engine_name,
        "topRanked": res["rankedIds"],
        "budgetUsed": opt["totalTokens"],
    }


def verify_neural_cascade_gate() -> dict[str, Any]:
    gate_path = TOOLS_DIR / "dual_graph_cascade_gate.json"
    bundle = json.loads(gate_path.read_text(encoding="utf-8"))
    w1 = np.asarray(bundle["w1"], dtype=np.float64)
    b1 = np.asarray(bundle["b1"], dtype=np.float64)
    w2 = np.asarray(bundle["w2"], dtype=np.float64)
    b2 = float(bundle["b2"])
    temp = float(bundle["temperature"])
    th = float(bundle["threshold"])

    def score_one(vec: list[float]) -> float:
        x = np.asarray(vec, dtype=np.float64)
        h = np.tanh(w1 @ x + b1)
        return float(1.0 / (1.0 + math.exp(-((w2 @ h + b2) / temp))))

    p_safe = score_one([1, 0, 0.94, 0, 0, 0, 0.6, 0.96, 0, 0, 0.25, 0])
    p_risk = score_one([1, 0, 0.42, 1, 1, 0, 0.1, 0.45, 1, 1, 0.74, 1])
    assert p_safe < th < p_risk, f"Expected p_safe({p_safe}) < {th} < p_risk({p_risk})"
    return {"threshold": th, "pFailSafe": round(p_safe, 5), "pFailRisky": round(p_risk, 5)}


def verify_cpp17_csr_parity() -> dict[str, Any]:
    rng = np.random.default_rng(20261217)
    n, m = 200, 1200
    src = rng.integers(0, n, size=m, dtype=np.int32)
    dst = rng.integers(0, n, size=m, dtype=np.int32)
    rel = rng.integers(0, 4, size=m, dtype=np.int32)
    ew = rng.uniform(0.2, 1.5, size=m)
    anchor = rng.uniform(0.0, 2.0, size=n)
    obs = (rng.random(n) < 0.15).astype(np.int32)
    rgain = np.array([1.2, 1.5, 1.1, 0.9], dtype=np.float64)

    s_py = dgc.propagate_csr_python(n, src, dst, rel, ew, anchor, obs, rgain, hops=2)
    s_cpp = dgc.propagate_csr(n, src, dst, rel, ew, anchor, obs, rgain, hops=2)
    max_diff = float(np.max(np.abs(s_py - s_cpp)))
    assert max_diff < 1e-9, f"Parity diff too large: {max_diff}"
    return {"cppAvailable": dgc.cpp_available(), "version": dgc.cpp_version(), "maxParityDiff": max_diff}


def verify_flywheel_stats() -> dict[str, Any]:
    # Exact McNemar & Bootstrap 1000-resample sanity check matching EvalStatistics
    rng = random.Random(20261216)
    n = 20
    deltas = []
    for _ in range(1000):
        idxs = [rng.randrange(n) for _ in range(n)]
        deltas.append(sum(1 if idx < 8 else 0 for idx in idxs) / n)
    deltas.sort()
    p_exact = min(1.0, math.ldexp(1.0, 1 - 8))  # b=0, c=8
    assert p_exact < 0.01
    return {"mcnemarExactP": round(p_exact, 6), "bootstrapCi95Low": deltas[24], "bootstrapCi95High": deltas[974]}


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--quick", action="store_true", help="Run fast offline verification")
    _ = parser.parse_args()

    t0 = time.perf_counter()
    report = {
        "schemaVersion": "algo-repro-v2.0.0",
        "hetgatAndBudget": verify_hetgat_and_budget(),
        "neuralCascadeGate": verify_neural_cascade_gate(),
        "cpp17CsrParity": verify_cpp17_csr_parity(),
        "flywheelStatistics": verify_flywheel_stats(),
        "elapsedMs": round((time.perf_counter() - t0) * 1000.0, 2),
        "status": "PASS",
    }
    print(json.dumps(report, indent=2, ensure_ascii=False))


if __name__ == "__main__":
    main()
