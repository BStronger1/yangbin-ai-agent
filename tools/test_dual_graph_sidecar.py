import http.client
from http.server import ThreadingHTTPServer
import json
import threading
import unittest

from tools.dual_graph_sidecar import DualGraphSidecarEngine, make_handler


class TestDualGraphSidecar(unittest.TestCase):
    def test_loopback_health_rank_and_optimize(self):
        engine = DualGraphSidecarEngine()
        server = ThreadingHTTPServer(("127.0.0.1", 0), make_handler(engine))
        port = server.server_address[1]
        t = threading.Thread(target=server.serve_forever, daemon=True)
        t.start()
        try:
            conn = http.client.HTTPConnection("127.0.0.1", port, timeout=3)
            conn.request("GET", "/health")
            r = conn.getresponse()
            self.assertEqual(r.status, 200)
            health = json.loads(r.read().decode("utf-8"))
            self.assertEqual(health["status"], "ok")
            self.assertIn(health["engine"], ("cpp17_csr", "numpy_hetgat", "heuristic_fallback"))

            payload = {
                "query": "why AlphaEngine",
                "items": [
                    {"id": "n1", "key": "AlphaEngine", "text": "AlphaEngine depends on RelayX"},
                    {"id": "n2", "key": "Relay", "text": "RelayX causes OutcomeZ"},
                    {"id": "n3", "key": "Old", "text": "AlphaEngine old", "supersededBy": "n1"},
                ],
                "edges": [
                    {"from": "n1", "to": "n2", "relation": "CAUSAL_BRIDGE", "weight": 0.95}
                ],
            }
            conn.request("POST", "/v1/dual-graph/rank", body=json.dumps(payload), headers={"Content-Type": "application/json"})
            r2 = conn.getresponse()
            self.assertEqual(r2.status, 200)
            ranked = json.loads(r2.read().decode("utf-8"))
            self.assertEqual(len(ranked["scores"]), 3)
            self.assertNotEqual(ranked["rankedIds"][0], "n3")

            opt_req = {"scores": ranked["scores"], "tokens": [120, 110, 90], "budgetTokens": 240}
            conn.request("POST", "/v1/dual-graph/optimize", body=json.dumps(opt_req), headers={"Content-Type": "application/json"})
            r3 = conn.getresponse()
            self.assertEqual(r3.status, 200)
            opt = json.loads(r3.read().decode("utf-8"))
            self.assertLessEqual(opt["totalTokens"], 240.0)
            conn.close()
        finally:
            server.shutdown()
            server.server_close()


if __name__ == "__main__":
    unittest.main()
