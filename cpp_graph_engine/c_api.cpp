#include "csr_graph.hpp"
#include "hybrid_search.hpp"

#include <cstdint>
#include <cstring>

#ifdef _WIN32
#define DG_EXPORT __declspec(dllexport)
#else
#define DG_EXPORT __attribute__((visibility("default")))
#endif

extern "C" {

DG_EXPORT int32_t dg_propagate_csr(
    int32_t num_nodes,
    int32_t num_edges,
    const int32_t* src,
    const int32_t* dst,
    const int32_t* rel,
    const double* edge_w,
    const double* anchor,
    const int32_t* obsolete_mask,
    const double* rel_gain,
    int32_t num_rel_gain,
    int32_t hops,
    double decay,
    double obsolete_penalty,
    double* out_scores
) {
    if (num_nodes <= 0 || !anchor || !out_scores) {
        return -1;
    }
    dualgraph::CsrGraph g;
    g.build_from_coo(num_nodes, num_edges, src, dst, rel, edge_w, num_rel_gain > 0 ? num_rel_gain : 4);
    g.propagate_scores(
        anchor, obsolete_mask, rel_gain, num_rel_gain, hops, decay, obsolete_penalty, out_scores
    );
    return 0;
}

DG_EXPORT void* dg_graph_create(
    int32_t num_nodes,
    int32_t num_edges,
    const int32_t* src,
    const int32_t* dst,
    const int32_t* rel,
    const double* edge_w,
    int32_t num_rels
) {
    auto* g = new dualgraph::CsrGraph();
    g->build_from_coo(num_nodes, num_edges, src, dst, rel, edge_w, num_rels);
    return static_cast<void*>(g);
}

DG_EXPORT void dg_graph_free(void* handle) {
    delete static_cast<dualgraph::CsrGraph*>(handle);
}

DG_EXPORT int32_t dg_graph_query(
    void* handle,
    const double* anchor,
    const int32_t* obsolete_mask,
    const double* rel_gain,
    int32_t num_rel_gain,
    int32_t hops,
    double decay,
    double obsolete_penalty,
    double* out_scores
) {
    if (!handle || !anchor || !out_scores) {
        return -1;
    }
    auto* g = static_cast<dualgraph::CsrGraph*>(handle);
    g->propagate_scores(
        anchor, obsolete_mask, rel_gain, num_rel_gain, hops, decay, obsolete_penalty, out_scores
    );
    return 0;
}

DG_EXPORT int32_t dg_rrf_fuse(
    int32_t n_docs,
    const double* score_a,
    const double* score_b,
    int32_t k_rrf,
    double weight_a,
    double weight_b,
    double* out_rrf
) {
    if (n_docs <= 0 || !score_a || !score_b || !out_rrf) {
        return -1;
    }
    dualgraph::compute_rrf_scores(n_docs, score_a, score_b, k_rrf, weight_a, weight_b, out_rrf);
    return 0;
}

DG_EXPORT int32_t dg_topk(int32_t n_docs, const double* scores, int32_t k, int32_t* out_idx) {
    return dualgraph::topk_indices(n_docs, scores, k, out_idx);
}

DG_EXPORT const char* dg_version() {
    return "dualgraph-cpp17-csr-v2.0.0";
}

} // extern "C"
