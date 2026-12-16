"""Pure-stdlib + NumPy Dual-Graph HTTP sidecar (/health, /v1/dual-graph/rank, /v1/dual-graph/optimize).

Runs without PyTorch at serving time using exported .npz HetGAT weights and optionally
the R13 C++17 CSR engine when compiled.
"""
from __future__ import annotations

import argparse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import math
from pathlib import Path
import re
import sys
from typing import Any

import numpy as np

DEFAULT_WEIGHTS = Path(__file__).resolve().parent / "dual_graph_hetgat.npz"

_CAMEL_RE = re.compile(r"([a-z])([A-Z])")
_TOKEN_RE = re.compile(r"[a-z0-9]+|[\u4e00-\u9fff]")
_CAUSAL_Q = re.compile(r"(?i)\b(?:why|because|cause|root|chain|impact|effect|origin|mechanism|depend|trace)\b|为什么|因果|依赖|链路")
_TEMP_Q = re.compile(r"(?i)\b(?:latest|current|now|migrated|active|present|updated|history|previous)\b|最新|目前|现在|变更|迁移")
_CAP_Q = re.compile(r"(?i)\b(?:route|plan|capability|strategy|pipeline|execute|dispatch|optimize|budget)\b|路由|能力|规划|策略")

REL_TO_IDX = {
    "ENTITY_COOCCUR": 0,
    "CAUSAL_BRIDGE": 1,
    "TEMPORAL_NEXT": 2,
    "CAPABILITY_LINK": 3,
    "SAME_SESSION_SEQ": 4,
    "CONFLICT_EDGE": 5,
}


def _tokenize(text: str) -> list[str]:
    expanded = _CAMEL_RE.sub(r"\1 \2", str(text or ""))
    return _TOKEN_RE.findall(expanded.lower())


def _silu(x: np.ndarray) -> np.ndarray:
    return x / (1.0 + np.exp(-np.clip(x, -30.0, 30.0)))


def _sigmoid(x: np.ndarray) -> np.ndarray:
    return 1.0 / (1.0 + np.exp(-np.clip(x, -30.0, 30.0)))


def _softplus(x: float | np.ndarray) -> float | np.ndarray:
    return np.log1p(np.exp(-np.abs(x))) + np.maximum(x, 0.0)


def _leaky_relu(x: np.ndarray, neg_slope: float = 0.2) -> np.ndarray:
    return np.where(x >= 0.0, x, neg_slope * x)


def _layer_norm(x: np.ndarray, w: np.ndarray, b: np.ndarray, eps: float = 1e-5) -> np.ndarray:
    mean = np.mean(x, axis=-1, keepdims=True)
    var = np.var(x, axis=-1, keepdims=True)
    return ((x - mean) / np.sqrt(var + eps)) * w + b


def _hetgat_layer(
    h: np.ndarray,
    q_vec: np.ndarray,
    edge_src: np.ndarray,
    edge_dst: np.ndarray,
    edge_rel: np.ndarray,
    edge_w: np.ndarray,
    weights: dict[str, np.ndarray],
    prefix: str,
) -> np.ndarray:
    n = h.shape[0]
    if edge_src.size == 0:
        return _layer_norm(h, weights[f"{prefix}.norm.weight"], weights[f"{prefix}.norm.bias"])
    rel_gates = _sigmoid(q_vec @ weights[f"{prefix}.q_gate.weight"].T + weights[f"{prefix}.q_gate.bias"])
    h_msg = h @ weights[f"{prefix}.w_msg.weight"].T
    h_dst = h @ weights[f"{prefix}.w_dst.weight"].T
    src_f = h_msg[edge_src]
    dst_f = h_dst[edge_dst]
    r_emb = weights[f"{prefix}.rel_emb"][edge_rel]
    a_vec = weights[f"{prefix}.attn_vec"][edge_rel]
    g_e = rel_gates[edge_rel]
    logits = np.sum(_leaky_relu(src_f + dst_f + r_emb, 0.2) * a_vec, axis=-1) * g_e + np.log(np.maximum(edge_w, 1e-4))
    max_pt = np.full((n,), -1e9, dtype=np.float64)
    np.maximum.at(max_pt, edge_dst, logits)
    exp_logits = np.exp(np.clip(logits - max_pt[edge_dst], -20.0, 20.0))
    sum_exp = np.ones((n,), dtype=np.float64)
    np.add.at(sum_exp, edge_dst, exp_logits)
    alpha = exp_logits / np.maximum(sum_exp[edge_dst], 1e-6)
    agg = np.zeros_like(h)
    np.add.at(agg, edge_dst, src_f * (alpha * g_e)[:, None])
    return _layer_norm(h + _silu(agg), weights[f"{prefix}.norm.weight"], weights[f"{prefix}.norm.bias"])


class DualGraphSidecarEngine:
    def __init__(self, weights_path: Path | None = None, cpp_lib: Any = None) -> None:
        wp = weights_path or DEFAULT_WEIGHTS
        self.weights = dict(np.load(wp)) if wp.is_file() else None
        if cpp_lib is None:
            cpp_dir = Path(__file__).resolve().parents[1] / "cpp_graph_engine"
            if str(cpp_dir) not in sys.path:
                sys.path.insert(0, str(cpp_dir))
            try:
                import dual_graph_cpp as _dgc

                if _dgc.cpp_available():
                    cpp_lib = _dgc
            except Exception:
                cpp_lib = None
        self.cpp_lib = cpp_lib
        self.engine_name = "cpp17_csr" if cpp_lib is not None else ("numpy_hetgat" if self.weights else "heuristic_fallback")

    def rank(self, query: str, items: list[dict[str, Any]], edges: list[dict[str, Any]] | None = None) -> dict[str, Any]:
        if not items:
            return {"scores": [], "rankedIds": [], "engine": self.engine_name}
        n = len(items)
        q_toks = _tokenize(query)
        q_set = set(q_toks)
        x = np.zeros((n, 16), dtype=np.float64)
        anchor = np.zeros((n,), dtype=np.float64)
        id_to_idx: dict[str, int] = {}

        for i, it in enumerate(items):
            iid = str(it.get("id", i))
            id_to_idx[iid] = i
            text = f"{it.get('key', '')} {it.get('text', '')}"
            d_toks = set(_tokenize(text))
            ov = len(q_set & d_toks) / max(len(q_set), 1)
            anchor[i] = ov
            x[i, 0] = ov
            x[i, 1] = ov * 0.85
            x[i, 2] = 1.0 if str(it.get("key", "")).lower() in str(query or "").lower() and it.get("key") else 0.0
            x[i, 5] = 0.8
            x[i, 6] = 1.0 if it.get("supersededBy") else 0.0
            x[i, 8] = 1.0

        es, ed, er, ew = [], [], [], []
        rel_inc = np.zeros((n, 4), dtype=np.float64)
        in_deg = np.zeros(n, dtype=np.float64)
        out_deg = np.zeros(n, dtype=np.float64)
        for e in edges or []:
            u = id_to_idx.get(str(e.get("from", "")))
            v = id_to_idx.get(str(e.get("to", "")))
            if u is None or v is None or u == v:
                continue
            rel_name = str(e.get("relation", "ENTITY_COOCCUR")).upper()
            r_idx = REL_TO_IDX.get(rel_name, 0)
            es.append(u); ed.append(v); er.append(r_idx); ew.append(float(e.get("weight", 0.9)))
            out_deg[u] += 1.0
            in_deg[v] += 1.0
            if r_idx == 1:
                rel_inc[v, 0] += 1.0
                rel_inc[u, 0] += 0.5
            elif r_idx == 2:
                rel_inc[v, 1] += 1.0
            elif r_idx == 0:
                rel_inc[v, 2] += 1.0
            elif r_idx == 3:
                rel_inc[v, 3] += 1.0
        for i in range(n):
            x[i, 3] = math.log1p(in_deg[i] + out_deg[i]) / 4.0
            x[i, 4] = math.log1p(in_deg[i]) / 3.0
            x[i, 12:16] = np.minimum(1.0, rel_inc[i] / 3.0)

        if self.cpp_lib is not None and hasattr(self.cpp_lib, "propagate_and_fuse"):
            scores_arr = self.cpp_lib.propagate_and_fuse(anchor, es, ed, er, ew, query)
        elif self.weights is not None:
            s_pos = np.maximum(anchor, 0.0)
            peak = float(np.max(s_pos)) if s_pos.size else 0.0
            probs = s_pos / (float(np.sum(s_pos)) + 1e-8) if float(np.sum(s_pos)) > 0 else np.ones(n) / max(n, 1)
            ent = float(-np.sum(probs * np.log(probs + 1e-9)) / math.log(max(n, 2))) if n > 1 else 0.0
            causal = 1.0 if _CAUSAL_Q.search(query or "") else 0.0
            temp = 1.0 if _TEMP_Q.search(query or "") else 0.0
            cap = 1.0 if _CAP_Q.search(query or "") else 0.0
            direct = 1.0 if (causal == 0 and temp == 0 and cap == 0) else 0.0
            q_vec = np.array([direct, causal, temp, cap, peak, ent], dtype=np.float64)

            es_a = np.array(es, dtype=np.int64)
            ed_a = np.array(ed, dtype=np.int64)
            er_a = np.array(er, dtype=np.int64)
            ew_a = np.array(ew, dtype=np.float64)

            h0 = _silu(x @ self.weights["in_proj.0.weight"].T + self.weights["in_proj.0.bias"])
            h1 = _hetgat_layer(h0, q_vec, es_a, ed_a, er_a, ew_a, self.weights, "layer1")
            h2 = _hetgat_layer(h1, q_vec, es_a, ed_a, er_a, ew_a, self.weights, "layer2")
            h3 = _hetgat_layer(h2, q_vec, es_a, ed_a, er_a, ew_a, self.weights, "layer3")
            q_exp = np.broadcast_to(q_vec[None, :], (n, 6))
            s1 = _silu(np.concatenate([h3, h0, q_exp], axis=-1) @ self.weights["scorer.0.weight"].T + self.weights["scorer.0.bias"])
            raw_neural = (s1 @ self.weights["scorer.2.weight"].T + self.weights["scorer.2.bias"]).squeeze(-1)
            kg_activity = np.clip(x[:, 12] + x[:, 13] + x[:, 15], 0.0, 1.0)
            neural = raw_neural * (0.05 + 0.95 * kg_activity)
            anc_gate = float(_softplus(q_vec @ self.weights["anchor_gate.weight"].T + self.weights["anchor_gate.bias"])[0]) + 2.5
            obs_pen = 25.0 + float(_softplus(self.weights["obs_penalty"]))
            scores_arr = anc_gate * anchor + neural - obs_pen * x[:, 6]
            scores_arr = np.where(x[:, 6] > 0.5, scores_arr - 100.0, scores_arr)
        else:
            scores_arr = anchor - 100.0 * x[:, 6]

        scores = [round(float(v), 6) for v in scores_arr]
        order = sorted(range(n), key=lambda i: (scores[i], -i), reverse=True)
        return {
            "scores": scores,
            "rankedIds": [str(items[i].get("id", i)) for i in order],
            "engine": self.engine_name,
        }

    def optimize(self, payload: dict[str, Any]) -> dict[str, Any]:
        scores = payload.get("scores", [])
        tokens = payload.get("tokens", [])
        budget_tokens = float(payload.get("budgetTokens", 2048))
        if not scores or len(scores) != len(tokens):
            return {"selectedIndices": [], "totalTokens": 0.0, "engine": self.engine_name}
        eff = [((float(s) / max(float(t), 1.0)), float(s), i) for i, (s, t) in enumerate(zip(scores, tokens))]
        eff.sort(reverse=True)
        sel: list[int] = []
        used = 0.0
        for _, sc, idx in eff:
            if sc <= -0.5:
                continue
            t = max(1.0, float(tokens[idx]))
            if used + t <= budget_tokens + 1e-9:
                sel.append(idx)
                used += t
        return {"selectedIndices": sel, "totalTokens": round(used, 2), "engine": self.engine_name}


def make_handler(engine: DualGraphSidecarEngine):
    class Handler(BaseHTTPRequestHandler):
        def log_message(self, format: str, *args: Any) -> None:
            return

        def _send_json(self, code: int, obj: dict[str, Any]) -> None:
            raw = json.dumps(obj).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def do_GET(self) -> None:
            if self.path == "/health":
                self._send_json(200, {"status": "ok", "engine": engine.engine_name})
                return
            self._send_json(404, {"error": "not_found"})

        def do_POST(self) -> None:
            length = int(self.headers.get("Content-Length", "0"))
            if length <= 0 or length > 2 * 1024 * 1024:
                self._send_json(400, {"error": "invalid_content_length"})
                return
            try:
                body = json.loads(self.rfile.read(length).decode("utf-8"))
            except Exception:
                self._send_json(400, {"error": "invalid_json"})
                return
            if self.path == "/v1/dual-graph/rank":
                self._send_json(200, engine.rank(body.get("query", ""), body.get("items", []), body.get("edges")))
            elif self.path == "/v1/dual-graph/optimize":
                self._send_json(200, engine.optimize(body))
            else:
                self._send_json(404, {"error": "not_found"})

    return Handler


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=18132)
    parser.add_argument("--weights", type=Path, default=DEFAULT_WEIGHTS)
    args = parser.parse_args()
    engine = DualGraphSidecarEngine(args.weights)
    server = ThreadingHTTPServer((args.host, args.port), make_handler(engine))
    try:
        server.serve_forever()
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
