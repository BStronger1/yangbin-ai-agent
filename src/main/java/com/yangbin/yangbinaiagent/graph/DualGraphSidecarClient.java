package com.yangbin.yangbinaiagent.graph;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.memory.HmmemLiteGraph;
import com.yangbin.yangbinaiagent.memory.MemoryService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * Optional local Dual-Graph HetGAT sidecar client (default disabled, fail-open to deterministic HmmemLiteGraph).
 */
@Service
public class DualGraphSidecarClient {
    private final boolean enabled;
    private final String sidecarUrl;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(180)).build();
    private final ObjectMapper json;

    @Autowired
    public DualGraphSidecarClient(
            ObjectMapper json,
            @Value("${app.dual-graph.sidecar-enabled:false}") boolean enabled,
            @Value("${app.dual-graph.sidecar-url:}") String sidecarUrl
    ) {
        this.json = json;
        this.enabled = enabled;
        this.sidecarUrl = sidecarUrl == null ? "" : sidecarUrl.strip();
    }

    public boolean isEnabled() {
        return enabled && !sidecarUrl.isBlank();
    }

    public List<HmmemLiteGraph.RankedItem> rerankOrFallback(
            String query,
            List<MemoryService.Item> items,
            HmmemLiteGraph fallbackGraph
    ) {
        List<HmmemLiteGraph.RankedItem> baseline = fallbackGraph.rankAdaptive(query, items).items();
        if (!isEnabled() || items == null || items.isEmpty()) {
            return baseline;
        }
        java.util.concurrent.CompletableFuture<HttpResponse<String>> pending = null;
        try {
            URI base = URI.create(sidecarUrl);
            if (!"http".equalsIgnoreCase(base.getScheme())
                    || !Set.of("127.0.0.1", "localhost").contains(base.getHost())) {
                return baseline;
            }
            List<Map<String, Object>> payloadItems = new ArrayList<>();
            for (MemoryService.Item it : items) {
                if (it == null || !"ACTIVE".equals(it.status)) continue;
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", it.id);
                row.put("key", Objects.toString(it.key, ""));
                row.put("text", Objects.toString(it.content, ""));
                if (it.supersededBy != null) row.put("supersededBy", it.supersededBy);
                payloadItems.add(row);
            }
            var summary = fallbackGraph.analyze(items);
            List<Map<String, Object>> edges = new ArrayList<>();
            for (var e : summary.edges()) {
                edges.add(Map.of("from", e.from(), "to", e.to(), "relation", e.relation().name(), "weight", e.weight()));
            }
            String body = json.writeValueAsString(Map.of(
                    "query", Objects.toString(query, ""),
                    "items", payloadItems,
                    "edges", edges
            ));
            URI target = URI.create(sidecarUrl.replaceAll("/+$", "") + "/v1/dual-graph/rank");
            var req = HttpRequest.newBuilder(target)
                    .timeout(Duration.ofMillis(250))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            pending = http.sendAsync(req, HttpResponse.BodyHandlers.ofString());
            var resp = pending.get(250, TimeUnit.MILLISECONDS);
            if (resp.statusCode() != 200) return baseline;
            var rootNode = json.readTree(resp.body());
            var node = rootNode.path("rankedIds");
            var scoresNode = rootNode.path("scores");
            if (!node.isArray() || node.isEmpty()) return baseline;

            Map<String, HmmemLiteGraph.RankedItem> byId = new LinkedHashMap<>();
            for (var r : baseline) byId.put(r.item().id, r);
            Map<String, MemoryService.Item> activeById = new LinkedHashMap<>();
            for (var it : items) {
                if (it != null && "ACTIVE".equals(it.status) && it.id != null) activeById.put(it.id, it);
            }
            List<HmmemLiteGraph.RankedItem> reordered = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (int i = 0; i < node.size(); i++) {
                String id = node.get(i).asText();
                var hit = byId.get(id);
                if (hit == null && activeById.containsKey(id)) {
                    double sc = scoresNode.isArray() && i < scoresNode.size() ? scoresNode.get(i).asDouble(0.1) : 0.1;
                    hit = new HmmemLiteGraph.RankedItem(activeById.get(id), 0.0, sc, null);
                }
                if (hit != null && seen.add(id)) {
                    reordered.add(hit);
                }
            }
            for (var r : baseline) {
                if (seen.add(r.item().id)) reordered.add(r);
            }
            return reordered;
        } catch (Exception ignored) {
            if (pending != null) pending.cancel(true);
            if (ignored instanceof InterruptedException) Thread.currentThread().interrupt();
            return baseline;
        }
    }
}
