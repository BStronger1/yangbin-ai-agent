import contextlib
import io
import json
import socket
import threading
import time
import unittest
from unittest.mock import patch

from tools import sidecar_launcher as launcher


class SidecarTest(unittest.TestCase):
    def test_plan_deterministic_without_io(self):
        with patch.object(launcher.subprocess, 'Popen') as start, patch.object(socket, 'socket') as connect:
            plan = launcher.plan(dict(reversed(list(launcher.DEFAULTS.items()))))
            self.assertEqual(plan, launcher.plan(launcher.DEFAULTS))
            self.assertEqual(plan['shutdown'], ['reranker', 'parser', 'router'])
            self.assertTrue(plan['valid'])
            start.assert_not_called()
            connect.assert_not_called()

    def test_localhost_pinned_to_ipv4(self):
        plan = launcher.plan({'parser': 'http://localhost:7000/health'})
        self.assertEqual(plan['startup'][0]['health'], 'http://127.0.0.1:7000/health')

    def test_invalid_topology(self):
        for config in ({}, {'unknown': launcher.DEFAULTS['router']},
                       {'router': 'http://localhost:80', 'parser': 'http://127.0.0.1:80/'}):
            with self.assertRaises(ValueError):
                launcher.plan(config)

    def test_reject_non_loopback_and_ambiguous_urls(self):
        for host in ['example.com', '10.0.0.1', '192.168.1.1', '169.254.169.254', '127.1', '127.0.0.2',
                     '0.0.0.0', 'localhost.example', 'localhost.', 'localhost@external', 'user:pw@localhost',
                     '2130706433', '[::1]', '127.0.0.1%00', 'LOCALHOST\n']:
            with self.subTest(host=host), self.assertRaises(ValueError):
                launcher.port_of(f'http://{host}:80')

    def test_reject_path_query_and_port_smuggling(self):
        for suffix in ['0', '65536', '-1', '80#x', '80/health?key=abc', '8/other', '80/../health', '80\r\n']:
            with self.assertRaises(ValueError):
                launcher.port_of('http://localhost:' + suffix)
        with self.assertRaises(ValueError):
            launcher.port_of('file:///tmp/a')

    def test_validate_before_first_probe(self):
        with patch.object(launcher, 'probe') as probe:
            with self.assertRaises(ValueError):
                launcher.health({'router': 'http://localhost:1', 'parser': 'http://external:2'})
            probe.assert_not_called()

    def test_explicit_only_and_no_secret_echo(self):
        for args in [['health'], ['plan', '--router', 'http://secret:private@localhost:80']]:
            with contextlib.redirect_stdout(io.StringIO()) as out:
                self.assertEqual(launcher.main(args), 2)
            self.assertFalse(json.loads(out.getvalue())['valid'])
            self.assertNotIn('private', out.getvalue())

    def test_timeout_bounds(self):
        for timeout in [0, -1, 5.1, float('nan')]:
            with self.assertRaises(ValueError):
                launcher.probe('http://localhost:80', timeout)

    def test_nearest_rank(self):
        self.assertEqual(launcher.percentile([5], 95), 5)
        values = list(range(20, 0, -1))
        self.assertEqual(launcher.percentile(values, 50), 10)
        self.assertEqual(launcher.percentile(values, 95), 19)
        with self.assertRaises(ValueError):
            launcher.percentile([], 50)

    def test_redirect_not_followed_and_response_not_logged(self):
        with socket.socket() as server:
            server.bind(('127.0.0.1', 0))
            server.listen()
            server.settimeout(2)
            def respond():
                with server.accept()[0] as conn:
                    conn.recv(1024)
                    conn.sendall(b'HTTP/1.1 302 Found\r\nLocation: http://localhost:1/private\r\n\r\n')
            worker = threading.Thread(target=respond)
            worker.start()
            with patch('socket.create_connection', wraps=socket.create_connection) as connect:
                result = launcher.probe('http://localhost:%d' % server.getsockname()[1])
                self.assertEqual(connect.call_count, 1)
            worker.join()
            self.assertFalse(result['ok'])
            self.assertNotIn('private', str(result))

    def test_stalled_loopback_is_bounded(self):
        with socket.socket() as server:
            server.bind(('127.0.0.1', 0))
            server.listen()
            start = time.monotonic()
            result = launcher.probe('http://localhost:%d' % server.getsockname()[1], .1)
            self.assertFalse(result['ok'])
            self.assertLess(time.monotonic() - start, 1.5)

    def test_open_skips_io_then_recovers(self):
        now = [0.]
        parser = launcher.Circuit(clock=lambda: now[0])
        router = launcher.Circuit(clock=lambda: now[0])
        with patch.object(launcher, 'probe', side_effect=[{'ok': x} for x in (False, False, True, True)]) as probe:
            self.assertEqual([parser.call('p') for _ in range(3)], ['failed', 'failed', 'short_circuit'])
            self.assertEqual(router.call('r'), 'ok')
            self.assertEqual(probe.call_count, 3)
            now[0] = 30
            self.assertEqual(parser.call('p'), 'ok')
            self.assertEqual(parser.failures, 0)

    def test_partial_startup_cleanup(self):
        popen = launcher.subprocess.Popen
        started = []
        def fail_second(*args, **kwargs):
            if started:
                raise OSError('private')
            started.append(popen(*args, **kwargs))
            return started[0]
        with patch.object(launcher.subprocess, 'Popen', side_effect=fail_second):
            report = launcher.rehearsal(1)
        self.assertNotIn('private', str(report))
        self.assertFalse(report['ok'])
        self.assertEqual(started[0].poll(), 0)
        self.assertEqual(report['shutdown']['residualProcesses'], 0)

    def test_three_children_fault_isolation_and_reaping(self):
        report = launcher.rehearsal(4, 3)
        self.assertTrue(report['ok'], report)
        self.assertEqual(report['load']['successful'], 12)
        self.assertGreater(report['load']['throughputRps'], 0)
        self.assertLessEqual(report['load']['p50Ms'], report['load']['p95Ms'])
        self.assertEqual(report['fault']['parser'][-1], 'short_circuit')
        for role in ('router', 'reranker'):
            self.assertEqual(report['fault'][role], ['ok'] * 3)
        self.assertEqual(report['shutdown'], {'exitCodes': dict.fromkeys(launcher.ROLES, 0),
                                               'forced': [], 'residualProcesses': 0})


if __name__ == '__main__':
    unittest.main()
