#pragma once

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <numeric>
#include <vector>

namespace dualgraph {

/**
 * Reciprocal Rank Fusion (RRF) + Partial Top-K Selection in C++17.
 * Exact parity with Python RRF fusion (`1.0 / (k_rrf + rank_1based)`).
 */
inline void compute_rrf_scores(
    int32_t n_docs,
    const double* score_a,
    const double* score_b,
    int32_t k_rrf,
    double weight_a,
    double weight_b,
    double* out_rrf
) {
    if (n_docs <= 0 || !score_a || !score_b || !out_rrf) {
        return;
    }
    const size_t N = static_cast<size_t>(n_docs);
    std::vector<int32_t> idx_a(N), idx_b(N);
    std::iota(idx_a.begin(), idx_a.end(), 0);
    std::iota(idx_b.begin(), idx_b.end(), 0);

    std::stable_sort(idx_a.begin(), idx_a.end(), [&](int32_t i, int32_t j) {
        return score_a[i] > score_a[j];
    });
    std::stable_sort(idx_b.begin(), idx_b.end(), [&](int32_t i, int32_t j) {
        return score_b[i] > score_b[j];
    });

    std::fill(out_rrf, out_rrf + N, 0.0);
    for (size_t rank0 = 0; rank0 < N; ++rank0) {
        out_rrf[idx_a[rank0]] += weight_a / static_cast<double>(k_rrf + static_cast<int32_t>(rank0) + 1);
        out_rrf[idx_b[rank0]] += weight_b / static_cast<double>(k_rrf + static_cast<int32_t>(rank0) + 1);
    }
}

/**
 * Partial Top-K sort returning descending node indices in O(N log K).
 */
inline int32_t topk_indices(int32_t n_docs, const double* scores, int32_t k, int32_t* out_idx) {
    if (n_docs <= 0 || k <= 0 || !scores || !out_idx) {
        return 0;
    }
    const int32_t kk = std::min(n_docs, k);
    std::vector<int32_t> perm(static_cast<size_t>(n_docs));
    std::iota(perm.begin(), perm.end(), 0);
    std::partial_sort(
        perm.begin(),
        perm.begin() + kk,
        perm.end(),
        [&](int32_t a, int32_t b) {
            if (scores[a] != scores[b]) return scores[a] > scores[b];
            return a < b;
        }
    );
    for (int32_t i = 0; i < kk; ++i) {
        out_idx[i] = perm[static_cast<size_t>(i)];
    }
    return kk;
}

} // namespace dualgraph
