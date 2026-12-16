"""Offline contracts for the Iter 12 loopback benchmark."""
import json
import socket
import threading
import time
import unittest
from unittest import mock

from tools import chaos_bench as bench


class ChaosBenchTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.before = set(threading.enumerate())
        started = time.perf_counter()
        cls.report = bench.run()
        cls.elapsed = time.perf_counter() - started

    def test_invalid_targets_rejected_before_open(self):
        invalid = [None, '', 'http://localhost:123/', 'http://127.0.0.2:123/',
                   'http://127.0.0.1:12@example.invalid/', 'http://127.0.0.1:80\\@example.invalid/',
                   'http://127.0.0.1:80%40example.invalid/', 'http://127.0.0.1:1//example.invalid/',
                   'http://127.0.0.1:80\r\n/', 'http://127.0.0.1:0/', 'http://127.0.0.1:65536/',
                   'http://127.0.0.1/', 'http://[::1]:123/', 'file:///test', 'https://127.0.0.1:123/']
        with mock.patch.object(socket, 'create_connection') as connect:
            for url in invalid:
                with self.subTest(url=url), self.assertRaises(ValueError):
                    bench.run('target', url)
            connect.assert_not_called()

    def test_no_proxy_or_redirect_and_real_local_target(self):
        paths = []

        class Redirect(bench.Handler):
            def do_GET(self):
                paths.append(self.path)
                if self.path == '/start':
                    self.send_response(302)
                    self.send_header('Location', '/forbidden')
                else:
                    self.send_response(200)
                self.end_headers()

        with bench.Gateway(1) as server:
            server.RequestHandlerClass = Redirect
            origin = f'http://127.0.0.1:{server.server_port}'
            worker = threading.Thread(target=server.serve_forever, args=(.01,))
            worker.start()
            try:
                with mock.patch.object(bench.urllib.request, 'getproxies', side_effect=AssertionError):
                    rejected = bench.run('target', origin + '/start', 1, 1)
                    normal = bench.run('target', origin + '/health', 1, 1)
            finally:
                server.shutdown()
                worker.join()
        self.assertEqual(['/start', '/health'], paths)
        self.assertFalse(rejected['passed'])
        self.assertEqual({'http_302': 1}, rejected['scenarios']['target']['outcomes'])
        self.assertTrue(normal['passed'])
        self.assertIsNone(normal['scenarios']['target']['recovery_success_rate'])
        self.assertEqual(0, rejected['unclosed_connections'])

    def check_scenario(self, name, expected, rate):
        row = self.report['scenarios'][name]
        self.assertEqual({'requests': 8, 'outcomes': {expected: 8}, 'expected_outcome': expected,
                          'expected_error_rate': rate, 'observed_error_rate': rate,
                          'recovery_requests': 8, 'recovery_successes': 8, 'recovery_success_rate': 1}, row)

    def test_normal(self):
        self.check_scenario('normal', 'ok', 0)

    def test_rate_limit_and_cooldown(self):
        self.check_scenario('burst_429', 'http_429', 1)
        self.assertGreaterEqual(self.report['measurement_seconds'], 1)

    def test_stalled_body(self):
        self.check_scenario('timeout', 'timeout', 1)

    def test_truncated_sse_is_not_success(self):
        self.check_scenario('sse_disconnect', 'sse_incomplete', 1)

    def test_slow_reader_finishes_after_ack(self):
        self.check_scenario('slow_consumer', 'ok', 0)

    def test_threads_connections_and_port(self):
        self.assertEqual(0, self.report['thread_leak_delta'])
        self.assertEqual(0, self.report['unclosed_connections'])
        self.assertEqual(self.before, set(threading.enumerate()))
        self.assertTrue(self.report['port_closed'])
        with self.assertRaises(OSError):
            with socket.create_connection((bench.HOST, self.report['gateway_port']), timeout=.3):
                self.fail('listener survived shutdown')

    def test_report_schema_and_bounds(self):
        self.assertLess(self.elapsed, 15)
        report = json.loads(json.dumps(self.report, allow_nan=False))
        self.assertTrue(report['passed'])
        self.assertEqual('rehearsal', report['mode'])
        self.assertEqual(80, report['total_requests'])
        self.assertEqual(56, report['successful_requests'])
        self.assertGreater(report['effective_rps'], 0)
        self.assertIn('loopback', report['limitations'])
        self.assertIn('不等价于生产公网/云端多机 SLA', report['limitations'])
        ms = report['latency_ms']
        self.assertLessEqual(0, ms['p50'])
        self.assertLessEqual(ms['p50'], ms['p95'])
        self.assertLessEqual(ms['p95'], ms['p99'])

    def test_nearest_rank_and_success_only_rps(self):
        data = [('ok' if i % 2 else 'timeout', i, 0) for i in range(100, 0, -1)]
        self.assertEqual({'total_requests': 100, 'successful_requests': 50, 'effective_rps': 25,
                          'latency_ms': {'p50': 50, 'p95': 95, 'p99': 99}}, bench.statistics(data, 2))
        self.assertIsNone(bench.statistics([], 0)['latency_ms']['p99'])
        row = bench.summarize(data, 'timeout', data)
        self.assertEqual(.5, row['observed_error_rate'])
        self.assertEqual(.5, row['recovery_success_rate'])

    def test_exception_also_joins_gateway_and_pool(self):
        before = set(threading.enumerate())
        with mock.patch.object(bench, 'probe', side_effect=RuntimeError('stop')):
            with self.assertRaisesRegex(RuntimeError, 'stop'):
                bench.run()
        self.assertEqual(before, set(threading.enumerate()))

    def test_workload_limits_and_no_url_override(self):
        for args in [{'requests': 0}, {'requests': 33}, {'concurrency': 33}, {'url': 'http://127.0.0.1:1'}]:
            with self.assertRaises(ValueError):
                bench.run(**args)


if __name__ == '__main__':
    unittest.main()
