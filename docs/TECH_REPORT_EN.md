# Yangbin AI Agent v2.0.0 Technical Report: Dual-Graph RAG, Joint GRPO Routing, and C++17 CSR Acceleration

> **Verification Policy**: All reported metrics come exclusively from offline evaluations on strict `dev` / `heldout` splits (**$0.00 paid external APIs**), with explicit preservation of negative results and failure boundaries.

---

## 1. Executive Summary

To solve four core bottlenecks in production LLM Agent systems—**multi-hop recall collapse, obsolete-fact pollution, cloud API cost, and uncalibrated multimodal routing**—Yangbin AI Agent v2.0.0 introduces:

1. **Search-Ceiling Audit & Dual-Graph Formalization (R01–R04)**: On real LoCoMo-10 (`dev2=302`, `heldout8=1238`) and zero-vocabulary-overlap Stress benchmarks (`dev=48`, `heldout=96`), `Flat_Hybrid_RRF` achieves only **4.71% All-Gold@5** when multi-evidence aggregation is required (`k_min >= 2`), while `Flat_BM25` gets **0.0%** on causal multi-hop queries and suffers **100%** stale-fact pollution under temporal drift. We couple a provenance-aware **Knowledge Graph** with an owner-scoped **Capability Graph** behind fail-closed tenant boundaries.
2. **Pure-PyTorch Query-Conditioned HetGAT & Lagrangian Convex Budget Pruning (R05–R08)**: Trained strictly on `dev (N=48)`, our 3-layer `QueryConditionedHetGAT` achieves **100% Overall & Causal Recall@3** on blind `heldout (N=96)` (vs `50%` for `Adaptive_Rule_Iter07` and `0%` for `Flat_Hybrid_RRF`, exact McNemar $p=0.0$) with **100% Old-Fact Zero Pollution**. Lagrangian dual coordinate ascent finds the KKT optimal budget ratio (`0.55`), achieving **100% Gold Recall**, **−49.18% token reduction**, and **0 constraint violations**, exported to a `92,542 B` pure-NumPy `.npz` sidecar (`3.04e-6` max abs diff vs PyTorch).
3. **Lightweight KG Distillation, 12-Action Joint GRPO-Exact v2 & Online Flywheel (R09–R12)**:
   - Distilled structured extraction (`617,363` params) reaches **100% JSON schema validity**, **+10.85 pp Entity F1** (`0.5352` vs Regex `0.4267`), and **+45.12 pp Capability Intent Accuracy** (`66.97%` vs `21.85%`) at `10.96 ms/doc` on CPU (**−99.997%** extraction cost vs Cloud Pro).
   - **Joint GRPO-Exact v2 + Temperature-Calibrated Expected Utility (EU) Decoding** optimizes the 12-action joint space (`4 retrieval strategies × 3 tiers`) on Stage 1 frozen `test (n=109)`: Balanced mode hits **87.16% pass rate at −76.46% cost**, Quality hits **91.74% (−44.29% cost)**, outperforming Monte Carlo `GRPO-Sample (77.98%)` and `Static Rule (69.72%)` with ECE `0.0422` and AUCA `0.8962`.
   - Calibrated Neural Cascade Gate (`AUROC 0.9570`, `1.38e-7` parity) lifts post-cascade pass rate from `89.45%` (rules only) to `94.50%`, integrated with McNemar/Bootstrap `PROMOTE`/`REJECT_REGRESSION` safety gating.
4. **C++17 CSR Engine & Multimodal Routing (R13–R15)**: Zero-dependency C++17 CSR multi-hop engine compiles to both Windows `.dll` and Linux `.so`, hitting **`2.61 ms` P95 (`ctypes`) / `3.19 ms` (native)** at **100K nodes / 1M edges** (**19.76× vs NumPy**, **24.78×–30.3× vs Python**). Multimodal routing reaches **100% accuracy** with **0 hallucinations on unreadable scans** (vs `2/6` hallucinations on Always-Cloud) at **−53.44% cost**.

---

## 2. Core Quantitative Results

![HetGAT Ablation & Convex Budget Optimization](assets/v200-hetgat-ablation.svg)

![Joint GRPO-Exact v2 Pareto Frontier](assets/v200-joint-grpo-pareto.svg)

![C++17 CSR Scale Latency](assets/v200-cpp-scale-latency.svg)

---

## 3. Honest Negative Results & Failure Boundaries

1. **LoCoMo Zero-Shot Transfer Drop (R06)**: Evaluating the Stress-dev-trained `PyTorch_HetGAT` zero-shot on `LoCoMo heldout8 (n=160)` drops Recall@5 from `51.88%` (`Flat_Hybrid_RRF`) to `46.88%` (**−5.00 pp**). Unstructured dialogue co-occurrence edges add noise unless domain-adapted; therefore production uses a **regime-gated activation policy**.
2. **Unseen-Entity Triple Extraction Gap (R09)**: Under strict zero-vocab-overlap heldout, the `0.62M` hashed BiGRU achieves `0.1308` Triple F1 vs `0.3084` for deterministic syntax regex, motivating a **hybrid rule-plus-neural pipeline**.
3. **Overconfident Hallucination Boundary (R11 / R15)**: Neural Cascade leaves `4` high-confidence borderline false negatives on Stage 1 test (`92.06%` failure recall), and `VLM_Always_Cloud` hallucinates on `2/6` corrupt blurry charts when forced without an explicit `abstain -> UNREADABLE` guard.

---

## 4. Offline Reproducibility

```bash
python -B algo/reproduce_all.py --quick
```
