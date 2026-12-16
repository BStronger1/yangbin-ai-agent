# Yangbin AI Agent v2.0.0 — Reproducible Algorithm Suite

Zero-dependency standalone offline verification harness for the v2.0.0 Dual-Graph + Joint RL + C++17 CSR algorithms.

## Components
- `tools/dual_graph_hetgat.npz`: Exported pure-NumPy 3-layer Query-Conditioned HetGAT weights (`92,542 B`)
- `tools/dual_graph_sidecar.py`: Pure-NumPy + optional C++17 CSR HTTP loopback sidecar (`/health`, `/v1/dual-graph/rank`, `/v1/dual-graph/optimize`)
- `tools/dual_graph_cascade_gate.json`: Calibrated Neural Cascade Gate MLP weights (`6,917 B`)
- `cpp_graph_engine/`: Zero-dependency C++17 CSR heterogeneous propagation + RRF + Top-K library (`build.py`)
- `algo/reproduce_all.py`: End-to-end deterministic offline sanity & parity suite (`--quick`)

## Quick Verification
```bash
python -B algo/reproduce_all.py --quick
```
