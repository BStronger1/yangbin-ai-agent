package com.yangbin.yangbinaiagent.graph;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.yangbin.yangbinaiagent.memory.HmmemLiteGraph;
import com.yangbin.yangbinaiagent.memory.MemoryService;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class DualGraphSidecarClientTest {
    private static MemoryService.Item item(String id, String key, String content) {
        MemoryService.Item it = new MemoryService.Item();
        it.id = id;
        it.key = key;
        it.content = content;
        it.kind = "FACT";
        it.status = "ACTIVE";
        it.version = 1;
        return it;
    }

    @Test
    void disabledByDefaultAndRejectsNonLoopback() {
        ObjectMapper om = new ObjectMapper();
        DualGraphSidecarClient disabled = new DualGraphSidecarClient(om, false, "http://127.0.0.1:18132");
        assertFalse(disabled.isEnabled());

        DualGraphSidecarClient nonLoop = new DualGraphSidecarClient(om, true, "http://example.com:18132");
        var res = nonLoop.rerankOrFallback("Alpha", List.of(item("11111111-1111-1111-1111-111111111111", "Alpha", "Alpha uses Beta")), new HmmemLiteGraph());
        assertEquals(1, res.size());
    }

    @Test
    void loopbackSidecarReordersCandidatesWhenEnabled() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String id1 = "11111111-1111-1111-1111-111111111111";
        String id2 = "22222222-2222-2222-2222-222222222222";
        server.createContext("/v1/dual-graph/rank", ex -> {
            byte[] resp = ("{\"rankedIds\":[\"" + id2 + "\",\"" + id1 + "\"],\"scores\":[0.9,0.2]}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, resp.length);
            ex.getResponseBody().write(resp);
            ex.close();
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort();
            DualGraphSidecarClient client = new DualGraphSidecarClient(new ObjectMapper(), true, url);
            var out = client.rerankOrFallback("Alpha", List.of(
                    item(id1, "Alpha", "Alpha uses Relay"),
                    item(id2, "Outcome", "Relay causes Outcome")
            ), new HmmemLiteGraph());
            assertEquals(2, out.size());
            assertEquals(id2, out.get(0).item().id);
        } finally {
            server.stop(0);
        }
    }
}
