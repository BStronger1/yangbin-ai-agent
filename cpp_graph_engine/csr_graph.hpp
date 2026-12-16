#pragma once

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <vector>

namespace dualgraph {

/**
 * Compressed Sparse Row (CSR) heterogeneous directed graph engine.
 * Performs fast multi-hop query-conditioned message propagation with
 * temporal obsolescence mask enforcement (no stale-fact leakage).
 */
struct CsrGraph {
    int32_t num_nodes = 0;
    int32_t num_rels = 4;
    std::vector<int32_t> row_ptr;   // [num_nodes + 1]
    std::vector<int32_t> col_idx;   // [num_edges]
    std::vector<int32_t> rel_type;  // [num_edges]
    std::vector<double> edge_w;     // [num_edges]

    void clear(int32_t n, int32_t r = 4) {
        num_nodes = std::max<int32_t>(0, n);
        num_rels = std::max<int32_t>(1, r);
        row_ptr.assign(static_cast<size_t>(num_nodes) + 1, 0);
        col_idx.clear();
        rel_type.clear();
        edge_w.clear();
    }

    /** Builds CSR from unsorted COO arrays (src, dst, rel, weight). */
    void build_from_coo(
        int32_t n,
        int32_t num_edges,
        const int32_t* src,
        const int32_t* dst,
        const int32_t* rel,
        const double* w,
        int32_t r = 4
    ) {
        clear(n, r);
        if (n <= 0 || num_edges <= 0 || !src || !dst || !rel || !w) {
            return;
        }
        std::vector<int32_t> counts(static_cast<size_t>(n), 0);
        for (int32_t e = 0; e < num_edges; ++e) {
            int32_t u = src[e];
            int32_t v = dst[e];
            if (u >= 0 && u < n && v >= 0 && v < n) {
                counts[static_cast<size_t>(u)] += 1;
            }
        }
        for (int32_t i = 0; i < n; ++i) {
            row_ptr[static_cast<size_t>(i + 1)] = row_ptr[static_cast<size_t>(i)] + counts[static_cast<size_t>(i)];
        }
        const int32_t valid_edges = row_ptr[static_cast<size_t>(n)];
        col_idx.resize(static_cast<size_t>(valid_edges));
        rel_type.resize(static_cast<size_t>(valid_edges));
        edge_w.resize(static_cast<size_t>(valid_edges));

        std::vector<int32_t> cursor = row_ptr;
        for (int32_t e = 0; e < num_edges; ++e) {
            int32_t u = src[e];
            int32_t v = dst[e];
            if (u >= 0 && u < n && v >= 0 && v < n) {
                int32_t pos = cursor[static_cast<size_t>(u)]++;
                col_idx[static_cast<size_t>(pos)] = v;
                rel_type[static_cast<size_t>(pos)] = rel[e];
                edge_w[static_cast<size_t>(pos)] = w[e];
            }
        }
    }

    /**
     * Multi-hop CSR propagation from anchor vector:
     * s^{(l+1)}[v] += decay * sum_{u -> v} s^{(l)}[u] * rel_gain[r] * w[e]
     * Enforces hard obsolete_mask[i] penalty so superseded facts stay suppressed.
     */
    void propagate_scores(
        const double* anchor,
        const int32_t* obsolete_mask,
        const double* rel_gain,
        int32_t num_rel_gain,
        int32_t hops,
        double decay,
        double obsolete_penalty,
        double* out_scores
    ) const {
        if (num_nodes <= 0 || !anchor || !out_scores) {
            return;
        }
        const size_t N = static_cast<size_t>(num_nodes);
        std::vector<double> frontier(N, 0.0);
        std::vector<double> next_frontier(N, 0.0);

        for (size_t i = 0; i < N; ++i) {
            out_scores[i] = anchor[i];
            frontier[i] = anchor[i];
        }

        const int32_t clamped_hops = std::max<int32_t>(0, std::min<int32_t>(hops, 4));
        for (int32_t h = 0; h < clamped_hops; ++h) {
            std::fill(next_frontier.begin(), next_frontier.end(), 0.0);
            const double hop_scale = std::pow(decay, static_cast<double>(h + 1));
            for (int32_t u = 0; u < num_nodes; ++u) {
                const double fu = frontier[static_cast<size_t>(u)];
                if (fu <= 1e-9) {
                    continue;
                }
                const int32_t start = row_ptr[static_cast<size_t>(u)];
                const int32_t end = row_ptr[static_cast<size_t>(u + 1)];
                for (int32_t e = start; e < end; ++e) {
                    const int32_t v = col_idx[static_cast<size_t>(e)];
                    if (obsolete_mask && obsolete_mask[static_cast<size_t>(v)] != 0) {
                        continue;
                    }
                    const int32_t r = rel_type[static_cast<size_t>(e)];
                    // If source is obsolete, only follow TEMPORAL_NEXT (rel == 1)
                    if (obsolete_mask && obsolete_mask[static_cast<size_t>(u)] != 0 && r != 1) {
                        continue;
                    }
                    const double rg = (rel_gain && r >= 0 && r < num_rel_gain) ? rel_gain[r] : 1.0;
                    const double msg = fu * edge_w[static_cast<size_t>(e)] * rg * hop_scale;
                    next_frontier[static_cast<size_t>(v)] += msg;
                    out_scores[static_cast<size_t>(v)] += msg;
                }
            }
            frontier.swap(next_frontier);
        }

        if (obsolete_mask && obsolete_penalty > 0.0) {
            for (size_t i = 0; i < N; ++i) {
                if (obsolete_mask[i] != 0) {
                    out_scores[i] -= obsolete_penalty;
                }
            }
        }
    }
};

} // namespace dualgraph
