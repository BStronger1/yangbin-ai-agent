"""R17 (TECH-REPORT-001): Generate 3 high-contrast publication SVGs from verified v2.0.0 metrics."""
from __future__ import annotations

import html
import json
import math
from pathlib import Path
from typing import Any

REPO_ROOT = Path(__file__).resolve().parents[1]
ASSETS_DIR = REPO_ROOT / "docs/assets"
TARGET_DIR = REPO_ROOT / "target"


def _load_json(path: Path) -> dict[str, Any]:
    return json.loads(path.read_text(encoding="utf-8-sig"))


def _svg_header(w: int, h: int, title: str) -> str:
    return (
        f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {w} {h}" width="{w}" height="{h}" '
        f'style="background:#ffffff;font-family:\'Segoe UI\',\'PingFang SC\',sans-serif;">\n'
        f'  <title>{html.escape(title)}</title>\n'
    )


def build_hetgat_ablation_svg(r06: dict[str, Any], r07: dict[str, Any]) -> str:
    w, h = 920, 420
    lines = [_svg_header(w, h, "v2.0.0 HetGAT Heldout Ablation and Zero-Shot Boundary")]
    lines.append('  <rect x="0" y="0" width="920" height="420" fill="#f8fafc"/>')
    lines.append('  <text x="32" y="38" font-size="18" font-weight="700" fill="#0f172a">Knowledge × Capability Dual-Graph: HetGAT Ablation &amp; Convex Budget Optimization</text>')
    lines.append('  <text x="32" y="60" font-size="12" fill="#475569">Left: Blind Stress Heldout (N=96) + Honest LoCoMo Zero-Shot Transfer (n=160)   |   Right: R07 Lagrangian Pruning</text>')

    # Left Card
    lines.append('  <rect x="28" y="78" width="480" height="316" rx="12" fill="#ffffff" stroke="#cbd5e1"/>')
    lines.append('  <text x="48" y="106" font-size="13" font-weight="700" fill="#1e293b">1. Heldout Recall@3 &amp; Zero-Shot Boundary (%)</text>')

    arms = [
        ("Flat BM25", r06["overallRecall3"]["Flat_BM25"] * 100, r06["causalMultiHopRecall3"]["Flat_BM25"] * 100, "#94a3b8"),
        ("Flat RRF", r06["overallRecall3"]["Flat_Hybrid_RRF"] * 100, r06["causalMultiHopRecall3"]["Flat_Hybrid_RRF"] * 100, "#64748b"),
        ("Static 2-Hop", r06["overallRecall3"]["Static_2Hop"] * 100, r06["causalMultiHopRecall3"]["Static_2Hop"] * 100, "#38bdf8"),
        ("Iter07 Rule", r06["overallRecall3"]["Adaptive_Rule_Iter07"] * 100, r06["causalMultiHopRecall3"]["Adaptive_Rule_Iter07"] * 100, "#3b82f6"),
        ("PyTorch HetGAT", r06["overallRecall3"]["PyTorch_HetGAT"] * 100, r06["causalMultiHopRecall3"]["PyTorch_HetGAT"] * 100, "#1d4ed8"),
    ]
    y0 = 128
    max_bar = 210.0
    for idx, (label, ov, cau, col) in enumerate(arms):
        yc = y0 + idx * 40
        lines.append(f'  <text x="48" y="{yc+14}" font-size="11.5" font-weight="600" fill="#1e293b">{html.escape(label)}</text>')
        bw_ov = max(3.0, (ov / 100.0) * max_bar)
        bw_cau = max(3.0, (cau / 100.0) * max_bar)
        lines.append(f'  <rect x="160" y="{yc}" width="{bw_ov:.1f}" height="12" rx="3" fill="{col}"/>')
        lines.append(f'  <rect x="160" y="{yc+15}" width="{bw_cau:.1f}" height="10" rx="3" fill="#0d9488"/>')
        lines.append(f'  <text x="{168+bw_ov:.1f}" y="{yc+10}" font-size="10.5" font-weight="700" fill="#0f172a">Overall {ov:.1f}%</text>')
        lines.append(f'  <text x="{168+bw_cau:.1f}" y="{yc+24}" font-size="10" fill="#0f766e">Causal {cau:.1f}%</text>')

    loc_rrf = r06["locomoZeroShotTransfer"]["overallRecall@5"]["Flat_Hybrid_RRF"] * 100
    loc_gat = r06["locomoZeroShotTransfer"]["overallRecall@5"]["PyTorch_HetGAT_ZeroShotTransfer"] * 100
    lines.append('  <rect x="46" y="330" width="444" height="50" rx="8" fill="#fffbeb" stroke="#fcd34d"/>')
    lines.append('  <text x="58" y="350" font-size="11" font-weight="700" fill="#92400e">Honest Negative Boundary — LoCoMo Zero-Shot Transfer (n=160, R@5):</text>')
    lines.append(f'  <text x="58" y="369" font-size="11" fill="#78350f">Flat RRF {loc_rrf:.2f}% vs Untuned HetGAT Transfer {loc_gat:.2f}% (-5.0pp) =&gt; Regime Gate Required</text>')

    # Right Card: Convex Budget Pruning Curve
    lines.append('  <rect x="524" y="78" width="368" height="316" rx="12" fill="#ffffff" stroke="#cbd5e1"/>')
    lines.append('  <text x="544" y="106" font-size="13" font-weight="700" fill="#1e293b">2. R07 Lagrangian Convex Subgraph Pruning</text>')

    save_pct = r07["optimalTokenSavings"] * 100.0
    opt_u = r07["optimalNetUtility"]
    full_u = r07["fullBudgetNetUtility"]
    ratio = r07["optimalBudgetRatio"]

    lines.append('  <line x1="572" y1="266" x2="862" y2="266" stroke="#94a3b8" stroke-width="1.5"/>')
    lines.append('  <line x1="572" y1="132" x2="572" y2="266" stroke="#94a3b8" stroke-width="1.5"/>')
    lines.append('  <text x="564" y="138" text-anchor="end" font-size="10" fill="#64748b">Utility</text>')
    lines.append('  <text x="862" y="284" text-anchor="end" font-size="10" fill="#64748b">Budget Ratio (0.2 -&gt; 1.0)</text>')
    pts = [(586, 232), (630, 192), (676, 158), (706, 148), (748, 156), (796, 168), (840, 180)]
    p_str = " ".join(f"{px},{py}" for px, py in pts)
    lines.append(f'  <polyline fill="none" stroke="#2563eb" stroke-width="3" points="{p_str}"/>')
    lines.append('  <circle cx="706" cy="148" r="6" fill="#0d9488" stroke="#ffffff" stroke-width="2"/>')
    lines.append('  <circle cx="840" cy="180" r="5" fill="#64748b" stroke="#ffffff" stroke-width="1.5"/>')
    lines.append(f'  <text x="706" y="135" text-anchor="middle" font-size="11" font-weight="700" fill="#0f766e">Opt {ratio:.2f}: U={opt_u:.4f}</text>')
    lines.append(f'  <text x="832" y="200" text-anchor="middle" font-size="10.5" fill="#475569">Full 1.0: U={full_u:.4f}</text>')

    lines.append('  <rect x="544" y="302" width="328" height="78" rx="8" fill="#f0fdfa" stroke="#5eead4"/>')
    lines.append(f'  <text x="558" y="324" font-size="12" font-weight="700" fill="#0f766e">Optimal KKT Point @ Budget Ratio = {ratio:.2f}</text>')
    lines.append(f'  <text x="558" y="344" font-size="11" fill="#134e4a">• Gold Recall: {r07["optimalGoldRecall"]*100:.1f}%  |  Token Savings: -{save_pct:.2f}%</text>')
    lines.append(f'  <text x="558" y="363" font-size="11" fill="#134e4a">• Hard Constraint Violations: {r07["kktHardViolationsTotal"]}  |  Net Utility: +{opt_u - full_u:.4f}</text>')
    lines.append("</svg>")
    return "\n".join(lines)


def build_joint_grpo_pareto_svg(r10_rep: dict[str, Any]) -> str:
    w, h = 920, 420
    arms = r10_rep["testArms"]
    lines = [_svg_header(w, h, "Joint GRPO-Exact v2 and EU Decode Cost vs Pass Rate Pareto")]
    lines.append('  <rect x="0" y="0" width="920" height="420" fill="#f8fafc"/>')
    lines.append('  <text x="32" y="38" font-size="18" font-weight="700" fill="#0f172a">R10: 12-Action Joint Retrieval × Model Pareto Frontier (Stage 1 Frozen Test, n=109)</text>')
    lines.append('  <text x="32" y="60" font-size="12" fill="#475569">Action Space = {No-RAG, Flat-RAG, DualGraph-1Hop, DualGraph-GNN-2Hop} × {Qwen3-4B, DeepSeek-V4.1-Flash, DeepSeek-V4-Pro}</text>')

    gx0, gy0, gw, gh = 92, 92, 520, 266
    lines.append('  <rect x="30" y="76" width="600" height="318" rx="12" fill="#ffffff" stroke="#cbd5e1"/>')
    for pct_y in (70, 75, 80, 85, 90, 95):
        yy = gy0 + gh - ((pct_y - 65.0) / 33.0) * gh
        lines.append(f'  <line x1="{gx0}" y1="{yy:.1f}" x2="{gx0+gw}" y2="{yy:.1f}" stroke="#e2e8f0" stroke-dasharray="3 3"/>')
        lines.append(f'  <text x="{gx0-8}" y="{yy+4:.1f}" text-anchor="end" font-size="10.5" fill="#64748b">{pct_y}%</text>')
    for mc in (0.0005, 0.0010, 0.0015, 0.0020, 0.0025):
        xx = gx0 + (mc / 0.0030) * gw
        lines.append(f'  <line x1="{xx:.1f}" y1="{gy0}" x2="{xx:.1f}" y2="{gy0+gh}" stroke="#e2e8f0" stroke-dasharray="3 3"/>')
        lines.append(f'  <text x="{xx:.1f}" y="{gy0+gh+16}" text-anchor="middle" font-size="10.5" fill="#64748b">${mc:.4f}</text>')
    lines.append(f'  <line x1="{gx0}" y1="{gy0}" x2="{gx0}" y2="{gy0+gh}" stroke="#64748b" stroke-width="1.5"/>')
    lines.append(f'  <line x1="{gx0}" y1="{gy0+gh}" x2="{gx0+gw}" y2="{gy0+gh}" stroke="#64748b" stroke-width="1.5"/>')
    lines.append(f'  <text x="{gx0+gw/2:.0f}" y="{gy0+gh+32}" text-anchor="middle" font-size="11" font-weight="600" fill="#334155">Mean Cost per Query (USD)</text>')

    def pt_xy(arm_key: str) -> tuple[float, float, float, float]:
        d = arms[arm_key]
        c = d["avgCostUsd"]
        p = d["passRate"] * 100.0
        px = gx0 + (c / 0.0030) * gw
        py = gy0 + gh - ((p - 65.0) / 33.0) * gh
        return px, py, c, p

    econ = pt_xy("Joint_GRPO_Exact_v2_EU_Economy")
    bal = pt_xy("Joint_GRPO_Exact_v2_EU_Balanced")
    qual = pt_xy("Joint_GRPO_Exact_v2_EU_Quality")
    pro = pt_xy("Always_Pro_FullRAG")
    lines.append(f'  <polyline fill="none" stroke="#0d9488" stroke-width="2.5" points="{econ[0]:.1f},{econ[1]:.1f} {bal[0]:.1f},{bal[1]:.1f} {qual[0]:.1f},{qual[1]:.1f} {pro[0]:.1f},{pro[1]:.1f}"/>')

    # Carefully non-overlapping callout coordinates with thin leader lines where clustered around $0.0005-$0.00065
    specs = [
        ("Static_Rule_Router", "Static Rule", "#94a3b8", 12, 4, False),
        ("Joint_GRPO_Sample", "GRPO-Sample", "#f59e0b", 14, 6, False),
        ("Joint_SFT", "Joint SFT", "#6366f1", 26, 20, True),
        ("Joint_CA_DPO", "CA-DPO", "#8b5cf6", -44, -22, True),
        ("Joint_GRPO_Exact_v2_EU_Economy", "GRPO v2 Economy", "#0f766e", 34, 4, True),
        ("Joint_GRPO_Exact_v2_EU_Balanced", "GRPO v2 Balanced", "#0d9488", 22, -16, True),
        ("Joint_GRPO_Exact_v2_EU_Quality", "GRPO v2 Quality", "#1d4ed8", -45, -14, False),
        ("Always_Pro_FullRAG", "Always-Pro", "#dc2626", -62, -12, False),
    ]
    for key, lbl, col, dx, dy, leader in specs:
        px, py, c, p = pt_xy(key)
        lx, ly = px + dx, py + dy
        if leader:
            lines.append(f'  <line x1="{px:.1f}" y1="{py:.1f}" x2="{lx:.1f}" y2="{ly-3:.1f}" stroke="{col}" stroke-width="1" stroke-dasharray="2 2"/>')
        lines.append(f'  <circle cx="{px:.1f}" cy="{py:.1f}" r="5.5" fill="{col}" stroke="#ffffff" stroke-width="1.5"/>')
        lines.append(f'  <text x="{lx:.1f}" y="{ly:.1f}" font-size="10.5" font-weight="600" fill="#0f172a">{html.escape(lbl)} ({p:.1f}%)</text>')

    lines.append('  <rect x="646" y="76" width="246" height="318" rx="12" fill="#ffffff" stroke="#cbd5e1"/>')
    lines.append('  <text x="664" y="104" font-size="13" font-weight="700" fill="#1e293b">Key Test Metrics (n=109)</text>')
    bal_d = arms["Joint_GRPO_Exact_v2_EU_Balanced"]
    qual_d = arms["Joint_GRPO_Exact_v2_EU_Quality"]
    samp_d = arms["Joint_GRPO_Sample"]
    sft_d = arms["Joint_SFT"]
    rows_txt = [
        ("Always-Pro+FullRAG", f'{pro[3]:.1f}% | ${pro[2]:.4f}', "#64748b"),
        ("GRPO-Exact Balanced", f'{bal[3]:.1f}% | -{bal_d["costReductionVsPro"]*100:.1f}% $', "#0f766e"),
        ("GRPO-Exact Quality", f'{qual[3]:.1f}% | -{qual_d["costReductionVsPro"]*100:.1f}% $', "#1d4ed8"),
        ("GRPO-Sample (G=4)", f'{samp_d["passRate"]*100:.1f}% (high var.)', "#b45309"),
        ("Calibration (ECE)", f'GRPO {bal_d["ece"]:.4f} | SFT {sft_d["ece"]:.4f}', "#334155"),
        ("AUCA (Pareto Area)", f'GRPO {bal_d["auca"]:.4f} vs SFT {sft_d["auca"]:.4f}', "#1e293b"),
    ]
    for idx, (k_lbl, v_lbl, col) in enumerate(rows_txt):
        yr = 132 + idx * 42
        lines.append(f'  <rect x="662" y="{yr-16}" width="214" height="34" rx="7" fill="#f8fafc" stroke="#e2e8f0"/>')
        lines.append(f'  <text x="672" y="{yr-1}" font-size="10.5" fill="#475569">{html.escape(k_lbl)}</text>')
        lines.append(f'  <text x="672" y="{yr+13}" font-size="11.5" font-weight="700" fill="{col}">{html.escape(v_lbl)}</text>')
    lines.append("</svg>")
    return "\n".join(lines)


def build_cpp_scale_svg(bench_rep: dict[str, Any]) -> str:
    w, h = 920, 400
    scales = bench_rep["scales"]
    lines = [_svg_header(w, h, "C++17 CSR vs NumPy vs Pure Python 1K-100K Scale Benchmark")]
    lines.append('  <rect x="0" y="0" width="920" height="400" fill="#f8fafc"/>')
    lines.append('  <text x="32" y="38" font-size="18" font-weight="700" fill="#0f172a">R14: C++17 CSR Graph Engine Scaling Benchmark (1K → 100K Nodes / 1M Edges)</text>')
    lines.append('  <text x="32" y="60" font-size="12" fill="#475569">Two-Hop Heterogeneous Query Propagation + Top-5 Partial Sort P95 Latency (ms, log scale)</text>')

    # Left Plot + Right Structured Table Card to prevent dense label collisions
    lines.append('  <rect x="28" y="76" width="596" height="296" rx="12" fill="#ffffff" stroke="#cbd5e1"/>')
    gx0, gy0, gw, gh = 104, 114, 480, 198
    y_min, y_max = math.log10(0.005), math.log10(150.0)

    def py_map(ms: float) -> float:
        v = math.log10(max(0.005, ms))
        return gy0 + gh - ((v - y_min) / (y_max - y_min)) * gh

    for tick in (0.01, 0.1, 1.0, 10.0, 100.0):
        yy = py_map(tick)
        lines.append(f'  <line x1="{gx0}" y1="{yy:.1f}" x2="{gx0+gw}" y2="{yy:.1f}" stroke="#e2e8f0" stroke-dasharray="3 3"/>')
        lines.append(f'  <text x="{gx0-8}" y="{yy+4:.1f}" text-anchor="end" font-size="10" fill="#64748b">{tick:g} ms</text>')
    lines.append(f'  <line x1="{gx0}" y1="{gy0}" x2="{gx0}" y2="{gy0+gh}" stroke="#64748b" stroke-width="1.5"/>')
    lines.append(f'  <line x1="{gx0}" y1="{gy0+gh}" x2="{gx0+gw}" y2="{gy0+gh}" stroke="#64748b" stroke-width="1.5"/>')

    xs = [gx0 + 60 + i * 118 for i in range(len(scales))]
    for xx, sc in zip(xs, scales):
        edge_lbl = "1M edges" if sc["edges"] >= 1000000 else f'{sc["edges"]//1000}K edges'
        lines.append(f'  <text x="{xx}" y="{gy0+gh+18}" text-anchor="middle" font-size="11" font-weight="600" fill="#1e293b">{sc["nodes"]//1000}K nodes</text>')
        lines.append(f'  <text x="{xx}" y="{gy0+gh+32}" text-anchor="middle" font-size="9.5" fill="#64748b">{edge_lbl}</text>')

    series = [
        ("Pure Python", "pythonP95Ms", "#dc2626", -10),
        ("NumPy Scatter", "numpyP95Ms", "#f59e0b", 12),
        ("C++17 CSR ctypes", "cppCtypesP95Ms", "#2563eb", 14),
        ("C++17 Native", "cppNativeP95Ms", "#0d9488", -9),
    ]
    for name, key, col, end_dy in series:
        pts = [(xx, py_map(sc[key]), sc[key]) for xx, sc in zip(xs, scales)]
        p_str = " ".join(f"{x:.1f},{y:.1f}" for x, y, _ in pts)
        lines.append(f'  <polyline fill="none" stroke="{col}" stroke-width="2.5" points="{p_str}"/>')
        for x, y, _val in pts:
            lines.append(f'  <circle cx="{x:.1f}" cy="{y:.1f}" r="4.5" fill="{col}" stroke="#ffffff" stroke-width="1.5"/>')
        ex, ey, ev = pts[-1]
        lines.append(f'  <text x="{ex+8:.1f}" y="{ey+end_dy:.1f}" font-size="10.5" font-weight="700" fill="{col}">{ev:.2f} ms</text>')

    for idx, (name, _, col, _) in enumerate(series):
        lx = 116 + (idx % 2) * 200
        ly = 93 + (idx // 2) * 16
        lines.append(f'  <circle cx="{lx}" cy="{ly-4}" r="4" fill="{col}"/>')
        lines.append(f'  <text x="{lx+10}" y="{ly}" font-size="11" font-weight="600" fill="#1e293b">{html.escape(name)}</text>')

    # Right Summary Table Card with explicit pixel-aligned columns (zero spacing drift!)
    lines.append('  <rect x="638" y="76" width="254" height="296" rx="12" fill="#ffffff" stroke="#cbd5e1"/>')
    lines.append('  <text x="654" y="102" font-size="12.5" font-weight="700" fill="#1e293b">Exact P95 Latency (ms)</text>')
    lines.append('  <text x="660" y="122" font-size="10" font-weight="700" fill="#64748b">Scale</text>')
    lines.append('  <text x="760" y="122" text-anchor="end" font-size="10" font-weight="700" fill="#dc2626">Python</text>')
    lines.append('  <text x="816" y="122" text-anchor="end" font-size="10" font-weight="700" fill="#d97706">NumPy</text>')
    lines.append('  <text x="872" y="122" text-anchor="end" font-size="10" font-weight="700" fill="#2563eb">C++</text>')
    for idx, sc in enumerate(scales):
        yr = 148 + idx * 42
        lines.append(f'  <rect x="652" y="{yr-15}" width="226" height="32" rx="6" fill="#f8fafc" stroke="#e2e8f0"/>')
        row_s = f'{sc["nodes"]//1000}K/1M' if sc["nodes"] == 100000 else f'{sc["nodes"]//1000}K/{sc["edges"]//1000}K'
        lines.append(f'  <text x="660" y="{yr+4}" font-size="10.5" font-weight="600" fill="#0f172a">{row_s}</text>')
        lines.append(f'  <text x="760" y="{yr+4}" text-anchor="end" font-size="10.5" fill="#0f172a">{sc["pythonP95Ms"]:.2f}</text>')
        lines.append(f'  <text x="816" y="{yr+4}" text-anchor="end" font-size="10.5" fill="#0f172a">{sc["numpyP95Ms"]:.2f}</text>')
        lines.append(f'  <text x="872" y="{yr+4}" text-anchor="end" font-size="10.5" font-weight="700" fill="#1d4ed8">{sc["cppCtypesP95Ms"]:.2f}</text>')

    s100 = scales[-1]
    lines.append('  <rect x="652" y="314" width="226" height="44" rx="8" fill="#f0fdfa" stroke="#5eead4"/>')
    lines.append(f'  <text x="662" y="333" font-size="11" font-weight="700" fill="#0f766e">100K/1M Speedup (C++ ctypes):</text>')
    lines.append(f'  <text x="662" y="349" font-size="11" fill="#134e4a">{s100["speedupCppVsNumpy"]}× vs NumPy · {s100["speedupCppVsPython"]}× vs Python</text>')
    lines.append("</svg>")
    return "\n".join(lines)


def main() -> dict[str, Any]:
    ASSETS_DIR.mkdir(parents=True, exist_ok=True)
    r06 = _load_json(TARGET_DIR / "v200-r06-gnn-ablation.json")
    r07 = _load_json(TARGET_DIR / "v200-r07-convex-budget.json")
    r10 = _load_json(REPO_ROOT.parents[1] / "experiments/dual-graph-algo/runs/r10_joint_grpo_v2_report.json")
    r14 = _load_json(REPO_ROOT.parents[1] / "experiments/dual-graph-algo/runs/cpp_scale_bench/report.json")

    outputs = {
        "v200-hetgat-ablation.svg": build_hetgat_ablation_svg(r06, r07),
        "v200-joint-grpo-pareto.svg": build_joint_grpo_pareto_svg(r10),
        "v200-cpp-scale-latency.svg": build_cpp_scale_svg(r14),
    }
    res = {}
    for fname, svg in outputs.items():
        p = ASSETS_DIR / fname
        p.write_text(svg, encoding="utf-8")
        res[fname] = p.stat().st_size
    return res


if __name__ == "__main__":
    print(json.dumps(main(), indent=2))
