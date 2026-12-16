#include "csr_graph.hpp"
#include "hybrid_search.hpp"

#include <chrono>
#include <cstdint>
#include <iomanip>
#include <iostream>
#include <random>
#include <vector>

int main() {
    struct Scale {
        int32_t nodes;
        int32_t edges;
        int32_t iters;
    };
    const Scale scales[] = {
        {1000, 10000, 200},
        {10000, 100000, 80},
        {50000, 500000, 30},
        {100000, 1000000, 20},
    };

    std::mt19937 rng(20261217);
    double rgain[4] = {1.25, 1.50, 1.05, 0.90};

    std::cout << "[\n";
    for (size_t s = 0; s < 4; ++s) {
        const auto sc = scales[s];
        std::vector<int32_t> src(sc.edges), dst(sc.edges), rel(sc.edges);
        std::vector<double> w(sc.edges);
        for (int32_t e = 0; e < sc.edges; ++e) {
            src[e] = static_cast<int32_t>(rng() % sc.nodes);
            dst[e] = static_cast<int32_t>(rng() % sc.nodes);
            rel[e] = e % 4;
            w[e] = 0.5 + 0.05 * (e % 10);
        }

        auto t_build0 = std::chrono::steady_clock::now();
        dualgraph::CsrGraph g;
        g.build_from_coo(sc.nodes, sc.edges, src.data(), dst.data(), rel.data(), w.data(), 4);
        auto t_build1 = std::chrono::steady_clock::now();
        double build_ms = std::chrono::duration<double, std::milli>(t_build1 - t_build0).count();

        std::vector<double> anchor(sc.nodes, 0.0), out(sc.nodes, 0.0);
        std::vector<int32_t> obs(sc.nodes, 0);
        for (int32_t i = 0; i < sc.nodes; i += 250) anchor[i] = 1.8;
        for (int32_t i = 10; i < sc.nodes; i += 20) obs[i] = 1;

        std::vector<double> lat_ms;
        lat_ms.reserve(sc.iters);
        for (int32_t it = 0; it < sc.iters; ++it) {
            auto t0 = std::chrono::steady_clock::now();
            g.propagate_scores(anchor.data(), obs.data(), rgain, 4, 2, 0.5, 25.0, out.data());
            int32_t top5[5] = {};
            dualgraph::topk_indices(sc.nodes, out.data(), 5, top5);
            auto t1 = std::chrono::steady_clock::now();
            lat_ms.push_back(std::chrono::duration<double, std::milli>(t1 - t0).count());
        }
        std::sort(lat_ms.begin(), lat_ms.end());
        double p50 = lat_ms[lat_ms.size() / 2];
        double p95 = lat_ms[std::min(lat_ms.size() - 1, (lat_ms.size() * 95) / 100)];
        std::cout << "  {\"nodes\": " << sc.nodes
                  << ", \"edges\": " << sc.edges
                  << ", \"buildMs\": " << std::fixed << std::setprecision(4) << build_ms
                  << ", \"p50Ms\": " << p50
                  << ", \"p95Ms\": " << p95
                  << ", \"checksum\": " << std::setprecision(6) << out[0]
                  << "}" << (s < 3 ? "," : "") << "\n";
    }
    std::cout << "]\n";
    return 0;
}
