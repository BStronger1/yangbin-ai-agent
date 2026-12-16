"""Python ctypes binding to C++17 CSR heterogeneous graph engine with graceful Python fallback."""
from __future__ import annotations

import ctypes
from pathlib import Path
import platform
from typing import Sequence

import numpy as np

HERE = Path(__file__).resolve().parent


def _load_lib() -> ctypes.CDLL | None:
    ext = ".dll" if platform.system() == "Windows" else ".so"
    cand = HERE / f"libdualgraph{ext}"
    if not cand.is_file():
        return None
    try:
        lib = ctypes.CDLL(str(cand))
    except OSError:
        return None

    lib.dg_propagate_csr.argtypes = [
        ctypes.c_int32,
        ctypes.c_int32,
        ctypes.POINTER(ctypes.c_int32),
        ctypes.POINTER(ctypes.c_int32),
        ctypes.POINTER(ctypes.c_int32),
        ctypes.POINTER(ctypes.c_double),
        ctypes.POINTER(ctypes.c_double),
        ctypes.POINTER(ctypes.c_int32),
        ctypes.POINTER(ctypes.c_double),
        ctypes.c_int32,
        ctypes.c_int32,
        ctypes.c_double,
        ctypes.c_double,
        ctypes.POINTER(ctypes.c_double),
    ]
    lib.dg_propagate_csr.restype = ctypes.c_int32

    lib.dg_graph_create.argtypes = [
        ctypes.c_int32,
        ctypes.c_int32,
        ctypes.POINTER(ctypes.c_int32),
        ctypes.POINTER(ctypes.c_int32),
        ctypes.POINTER(ctypes.c_int32),
        ctypes.POINTER(ctypes.c_double),
        ctypes.c_int32,
    ]
    lib.dg_graph_create.restype = ctypes.c_void_p

    lib.dg_graph_free.argtypes = [ctypes.c_void_p]
    lib.dg_graph_free.restype = None

    lib.dg_graph_query.argtypes = [
        ctypes.c_void_p,
        ctypes.POINTER(ctypes.c_double),
        ctypes.POINTER(ctypes.c_int32),
        ctypes.POINTER(ctypes.c_double),
        ctypes.c_int32,
        ctypes.c_int32,
        ctypes.c_double,
        ctypes.c_double,
        ctypes.POINTER(ctypes.c_double),
    ]
    lib.dg_graph_query.restype = ctypes.c_int32

    lib.dg_rrf_fuse.argtypes = [
        ctypes.c_int32,
        ctypes.POINTER(ctypes.c_double),
        ctypes.POINTER(ctypes.c_double),
        ctypes.c_int32,
        ctypes.c_double,
        ctypes.c_double,
        ctypes.POINTER(ctypes.c_double),
    ]
    lib.dg_rrf_fuse.restype = ctypes.c_int32

    lib.dg_topk.argtypes = [
        ctypes.c_int32,
        ctypes.POINTER(ctypes.c_double),
        ctypes.c_int32,
        ctypes.POINTER(ctypes.c_int32),
    ]
    lib.dg_topk.restype = ctypes.c_int32

    lib.dg_version.argtypes = []
    lib.dg_version.restype = ctypes.c_char_p
    return lib


_LIB = _load_lib()


def cpp_available() -> bool:
    return _LIB is not None


def cpp_version() -> str | None:
    if _LIB is None:
        return None
    raw = _LIB.dg_version()
    return raw.decode("utf-8") if raw else None


def propagate_csr_python(
    num_nodes: int,
    src: Sequence[int],
    dst: Sequence[int],
    rel: Sequence[int],
    edge_w: Sequence[float],
    anchor: Sequence[float],
    obsolete_mask: Sequence[int],
    rel_gain: Sequence[float],
    *,
    hops: int = 2,
    decay: float = 0.5,
    obsolete_penalty: float = 25.0,
) -> np.ndarray:
    adj: list[list[tuple[int, int, float]]] = [[] for _ in range(num_nodes)]
    for u, v, r, w in zip(src, dst, rel, edge_w):
        if 0 <= u < num_nodes and 0 <= v < num_nodes:
            adj[u].append((v, int(r), float(w)))
    out = np.array(anchor, dtype=np.float64, copy=True)
    frontier = out.copy()
    for h in range(max(0, min(hops, 4))):
        nxt = np.zeros(num_nodes, dtype=np.float64)
        scale = decay ** (h + 1)
        for u in range(num_nodes):
            fu = float(frontier[u])
            if fu <= 1e-9:
                continue
            for v, r, w in adj[u]:
                if obsolete_mask[v]:
                    continue
                if obsolete_mask[u] and r != 1:
                    continue
                rg = float(rel_gain[r]) if 0 <= r < len(rel_gain) else 1.0
                msg = fu * w * rg * scale
                nxt[v] += msg
                out[v] += msg
        frontier = nxt
    for i in range(num_nodes):
        if obsolete_mask[i]:
            out[i] -= obsolete_penalty
    return out


class PersistentCsrGraph:
    """Reusable C++ CSR handle for repeated fast queries without rebuild overhead."""

    def __init__(
        self,
        num_nodes: int,
        src: np.ndarray,
        dst: np.ndarray,
        rel: np.ndarray,
        edge_w: np.ndarray,
        num_rels: int = 4,
    ) -> None:
        if _LIB is None:
            raise RuntimeError("C++ shared library not built")
        src_a = np.ascontiguousarray(src, dtype=np.int32)
        dst_a = np.ascontiguousarray(dst, dtype=np.int32)
        rel_a = np.ascontiguousarray(rel, dtype=np.int32)
        ew_a = np.ascontiguousarray(edge_w, dtype=np.float64)
        self.num_nodes = int(num_nodes)
        self._handle = _LIB.dg_graph_create(
            ctypes.c_int32(self.num_nodes),
            ctypes.c_int32(len(src_a)),
            src_a.ctypes.data_as(ctypes.POINTER(ctypes.c_int32)),
            dst_a.ctypes.data_as(ctypes.POINTER(ctypes.c_int32)),
            rel_a.ctypes.data_as(ctypes.POINTER(ctypes.c_int32)),
            ew_a.ctypes.data_as(ctypes.POINTER(ctypes.c_double)),
            ctypes.c_int32(num_rels),
        )

    def query(
        self,
        anchor: np.ndarray,
        obsolete_mask: np.ndarray,
        rel_gain: np.ndarray,
        *,
        hops: int = 2,
        decay: float = 0.5,
        obsolete_penalty: float = 25.0,
    ) -> np.ndarray:
        a = np.ascontiguousarray(anchor, dtype=np.float64)
        obs = np.ascontiguousarray(obsolete_mask, dtype=np.int32)
        rg = np.ascontiguousarray(rel_gain, dtype=np.float64)
        out = np.zeros(self.num_nodes, dtype=np.float64)
        rc = _LIB.dg_graph_query(
            self._handle,
            a.ctypes.data_as(ctypes.POINTER(ctypes.c_double)),
            obs.ctypes.data_as(ctypes.POINTER(ctypes.c_int32)),
            rg.ctypes.data_as(ctypes.POINTER(ctypes.c_double)),
            ctypes.c_int32(len(rg)),
            ctypes.c_int32(hops),
            ctypes.c_double(decay),
            ctypes.c_double(obsolete_penalty),
            out.ctypes.data_as(ctypes.POINTER(ctypes.c_double)),
        )
        if rc != 0:
            raise RuntimeError("dg_graph_query failed")
        return out

    def close(self) -> None:
        if getattr(self, "_handle", None):
            _LIB.dg_graph_free(self._handle)
            self._handle = None

    def __del__(self) -> None:
        self.close()


def propagate_csr(
    num_nodes: int,
    src: Sequence[int],
    dst: Sequence[int],
    rel: Sequence[int],
    edge_w: Sequence[float],
    anchor: Sequence[float],
    obsolete_mask: Sequence[int],
    rel_gain: Sequence[float],
    *,
    hops: int = 2,
    decay: float = 0.5,
    obsolete_penalty: float = 25.0,
) -> np.ndarray:
    if _LIB is None or num_nodes <= 0:
        return propagate_csr_python(
            num_nodes,
            src,
            dst,
            rel,
            edge_w,
            anchor,
            obsolete_mask,
            rel_gain,
            hops=hops,
            decay=decay,
            obsolete_penalty=obsolete_penalty,
        )
    src_a = np.ascontiguousarray(src, dtype=np.int32)
    dst_a = np.ascontiguousarray(dst, dtype=np.int32)
    rel_a = np.ascontiguousarray(rel, dtype=np.int32)
    ew_a = np.ascontiguousarray(edge_w, dtype=np.float64)
    a = np.ascontiguousarray(anchor, dtype=np.float64)
    obs = np.ascontiguousarray(obsolete_mask, dtype=np.int32)
    rg = np.ascontiguousarray(rel_gain, dtype=np.float64)
    out = np.zeros(num_nodes, dtype=np.float64)
    rc = _LIB.dg_propagate_csr(
        ctypes.c_int32(num_nodes),
        ctypes.c_int32(len(src_a)),
        src_a.ctypes.data_as(ctypes.POINTER(ctypes.c_int32)),
        dst_a.ctypes.data_as(ctypes.POINTER(ctypes.c_int32)),
        rel_a.ctypes.data_as(ctypes.POINTER(ctypes.c_int32)),
        ew_a.ctypes.data_as(ctypes.POINTER(ctypes.c_double)),
        a.ctypes.data_as(ctypes.POINTER(ctypes.c_double)),
        obs.ctypes.data_as(ctypes.POINTER(ctypes.c_int32)),
        rg.ctypes.data_as(ctypes.POINTER(ctypes.c_double)),
        ctypes.c_int32(len(rg)),
        ctypes.c_int32(hops),
        ctypes.c_double(decay),
        ctypes.c_double(obsolete_penalty),
        out.ctypes.data_as(ctypes.POINTER(ctypes.c_double)),
    )
    if rc != 0:
        raise RuntimeError(f"dg_propagate_csr returned {rc}")
    return out


def rrf_fuse_cpp(score_a: Sequence[float], score_b: Sequence[float], *, k_rrf: int = 60, weight_a: float = 1.0, weight_b: float = 1.0) -> np.ndarray:
    a = np.ascontiguousarray(score_a, dtype=np.float64)
    b = np.ascontiguousarray(score_b, dtype=np.float64)
    n = len(a)
    out = np.zeros(n, dtype=np.float64)
    if _LIB is None or n <= 0:
        ord_a = np.argsort(-a, kind="mergesort")
        ord_b = np.argsort(-b, kind="mergesort")
        for r, idx in enumerate(ord_a):
            out[idx] += weight_a / (k_rrf + r + 1)
        for r, idx in enumerate(ord_b):
            out[idx] += weight_b / (k_rrf + r + 1)
        return out
    _LIB.dg_rrf_fuse(
        ctypes.c_int32(n),
        a.ctypes.data_as(ctypes.POINTER(ctypes.c_double)),
        b.ctypes.data_as(ctypes.POINTER(ctypes.c_double)),
        ctypes.c_int32(k_rrf),
        ctypes.c_double(weight_a),
        ctypes.c_double(weight_b),
        out.ctypes.data_as(ctypes.POINTER(ctypes.c_double)),
    )
    return out
