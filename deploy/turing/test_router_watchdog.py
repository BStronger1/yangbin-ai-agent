import json
from pathlib import Path
import tempfile
import unittest

import router_watchdog as wd


class FakeStop:
    def __init__(self, max_waits=50):
        self.stopped = False
        self.waits = []
        self.max_waits = max_waits

    def is_set(self):
        return self.stopped

    def set(self):
        self.stopped = True

    def wait(self, timeout):
        self.waits.append(timeout)
        if len(self.waits) >= self.max_waits:
            self.stopped = True
        return self.stopped


class FakeChild:
    def __init__(self, exit_after_polls=None, exit_code=1):
        self.exit_after_polls = exit_after_polls
        self.exit_code = exit_code
        self.polls = 0
        self.terminated = False
        self.killed = False
        self._code = None

    def poll(self):
        self.polls += 1
        if self._code is None and self.exit_after_polls is not None and self.polls >= self.exit_after_polls:
            self._code = self.exit_code
        return self._code

    def terminate(self):
        self.terminated = True
        self._code = -15

    def wait(self, timeout=None):
        return self._code

    def kill(self):
        self.killed = True
        self._code = -9


class RouterWatchdogTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.log_path = Path(self.tmp.name) / 'router-watchdog.jsonl'
        self.logger, self.handler = wd.build_logger(self.log_path)
        self.addCleanup(self.handler.close)

    def records(self):
        self.handler.flush()
        return [json.loads(line) for line in self.log_path.read_text(encoding='utf-8').splitlines()]

    def test_healthy_lifecycle_stops_cleanly_and_terminates_child(self):
        child = FakeChild()
        stop = FakeStop(max_waits=2)
        ok = wd.supervise(
            ['python', 'serve_router.py'], 18129, stop, self.logger,
            poll_interval=10.0, popen=lambda *a, **kw: child, health_fn=lambda p: True,
        )
        self.assertTrue(ok)
        self.assertTrue(child.terminated)
        events = [r['event'] for r in self.records()]
        self.assertEqual(events, ['watchdog_started', 'router_started', 'router_ready', 'watchdog_stopped'])

    def test_crash_triggers_bounded_exponential_backoff_and_recovery(self):
        children = [FakeChild(exit_after_polls=1, exit_code=137), FakeChild()]
        idx = {'i': 0}

        def spawn(*a, **kw):
            c = children[idx['i']]
            idx['i'] += 1
            return c

        stop = FakeStop(max_waits=3)
        ok = wd.supervise(
            ['python', 'serve_router.py'], 18129, stop, self.logger,
            poll_interval=10.0, base_backoff=2.0, max_backoff=30.0, max_restarts=5,
            popen=spawn, health_fn=lambda p: True,
        )
        self.assertTrue(ok)
        self.assertEqual(idx['i'], 2)
        recs = self.records()
        events = [r['event'] for r in recs]
        self.assertIn('router_exited', events)
        self.assertIn('router_restarting', events)
        restart_rec = [r for r in recs if r['event'] == 'router_restarting'][0]
        self.assertEqual(restart_rec['backoffSeconds'], 2.0)

    def test_consecutive_unhealthy_probes_restart_hung_process(self):
        children = [FakeChild(), FakeChild()]
        idx = {'i': 0}

        def spawn(*a, **kw):
            c = children[idx['i']]
            idx['i'] += 1
            return c

        # First startup healthy, then 2 consecutive failures -> restart -> healthy
        health_seq = iter([True, False, False, True, True, True])
        stop = FakeStop(max_waits=5)
        ok = wd.supervise(
            ['python', 'serve_router.py'], 18129, stop, self.logger,
            poll_interval=5.0, failure_threshold=2, base_backoff=1.0, max_restarts=3,
            popen=spawn, health_fn=lambda p: next(health_seq, True),
        )
        self.assertTrue(ok)
        self.assertTrue(children[0].terminated)
        self.assertEqual(idx['i'], 2)
        events = [r['event'] for r in self.records()]
        self.assertEqual(events.count('router_unhealthy'), 2)
        self.assertIn('router_restarting', events)

    def test_exhausted_restarts_fails_closed(self):
        stop = FakeStop(max_waits=50)
        ok = wd.supervise(
            ['python', 'serve_router.py'], 18129, stop, self.logger,
            poll_interval=1.0, base_backoff=1.0, max_backoff=4.0, max_restarts=2,
            popen=lambda *a, **kw: FakeChild(exit_after_polls=1, exit_code=1),
            health_fn=lambda p: False,
        )
        self.assertFalse(ok)
        events = [r['event'] for r in self.records()]
        self.assertIn('watchdog_exhausted', events)
        backoffs = [r['backoffSeconds'] for r in self.records() if r['event'] == 'router_restarting']
        self.assertEqual(backoffs, [1.0, 2.0])


if __name__ == '__main__':
    unittest.main()
