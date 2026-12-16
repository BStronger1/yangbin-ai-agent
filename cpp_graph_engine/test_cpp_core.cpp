#include "csr_graph.hpp"
#include "hybrid_search.hpp"

#include <cassert>
#include <cmath>
#include <iostream>
#include <vector>

int main() {
    // 1. Multi-hop CSR propagation + obsolete suppression guard
    dualgraph::CsrGraph g;
    // 0 -> 1 (causal rel=0, w=1.0), 1 -> 2 (causal rel=0, w=0.8), 3 (obsolete) -> 4 (temporal rel=1, w=1.0)
    int32_t src[] = {0, 1, 3};
    int32_t dst[] = {1, 2, 4};
    int32_t rel[] = {0, 0, 1};
    double w[] = {1.0, 0.8, 1.0};
    g.build_from_coo(5, 3, src, dst, rel, w, 4);

    double anchor[] = {2.0, 0.0, 0.0, 1.5, 0.0};
    int32_t obs[] = {0, 0, 0, 1, 0};
    double rgain[] = {1.2, 1.5, 1.0, 1.0};
    double out[5] = {};

    g.propagate_scores(anchor, obs, rgain, 4, 2, 0.5, 25.0, out);
    // hop1: 0->1: 2.0 * 1.0 * 1.2 * 0.5 = 1.2
    // hop2: 1->2: 1.2 * 0.8 * 1.2 * 0.25 = 0.288
    // 3 is obsolete (-25.0), 3->4 (rel=1 TEMPORAL_NEXT): 1.5 * 1.0 * 1.5 * 0.5 = 1.125
    assert(std::abs(out[0] - 2.0) < 1e-9);
    assert(std::abs(out[1] - 1.2) < 1e-9);
    assert(std::abs(out[2] - 0.288) < 1e-9);
    assert(out[3] < -20.0);
    assert(std::abs(out[4] - 1.125) < 1e-9);

    // 2. RRF + Top-K check
    double sa[] = {0.1, 0.9, 0.4, 0.7};
    double sb[] = {0.8, 0.7, 0.2, 0.9};
    double rrf[4] = {};
    dualgraph::compute_rrf_scores(4, sa, sb, 60, 1.0, 1.0, rrf);
    int32_t top2[2] = {};
    int32_t got = dualgraph::topk_indices(4, rrf, 2, top2);
    assert(got == 2);
    assert(top2[0] == 1 || top2[0] == 3);

    std::cout << "test_cpp_core: ALL ASSERTIONS PASSED\n";
    return 0;
}
