"""Bounded process supervisor & health watchdog for the local 64M router sidecar.

Pure stdlib (zero third-party deps). Supervises either the GPU PyTorch backend or
the zero-GPU ONNX INT8 CPU backend, probes loopback /health, restarts with bounded
exponential backoff on process crash or consecutive health failures, and emits
content-free JSONL lifecycle events (chmod 600).
"""
import argparse
import http.client
import json
import logging
from logging.handlers import RotatingFileHandler
import os
from pathlib import Path
import signal
import subprocess
import threading
import time


class PrivateRotatingHandler(RotatingFileHandler):
    def _open(self):
        descriptor = os.open(self.baseFilename, os.O_WRONLY | os.O_CREAT | os.O_APPEND, 0o600)
        return os.fdopen(descriptor, 'a', encoding='utf-8')


def build_logger(log_path: Path, max_bytes=1024 * 1024, backup_count=3):
    log_path = Path(log_path)
    log_path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    handler = PrivateRotatingHandler(log_path, maxBytes=max_bytes, backupCount=backup_count, encoding='utf-8')
    try:
        log_path.chmod(0o600)
    except OSError:
        pass
    handler.setFormatter(logging.Formatter('%(message)s'))
    logger = logging.Logger('yangbin.router-watchdog')
    logger.addHandler(handler)
    logger.setLevel(logging.INFO)
    logger.propagate = False
    return logger, handler


def emit(logger, event, **fields):
    allowed = {
        'watchdog_started', 'router_started', 'router_ready',
        'router_exited', 'router_unhealthy', 'router_restarting',
        'watchdog_exhausted', 'watchdog_stopped',
    }
    if event not in allowed:
        raise ValueError(f'Unknown watchdog event: {event}')
    record = {'time': time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime()), 'event': event}
    for key in ('port', 'attempt', 'backoffSeconds', 'consecutiveFailures', 'exitCode'):
        if key in fields and fields[key] is not None:
            record[key] = fields[key]
    logger.info(json.dumps(record, separators=(',', ':')))


def probe_router_health(port, timeout=2.0):
    """Return True iff loopback /health responds HTTP 200 with status=='ok'."""
    conn = http.client.HTTPConnection('127.0.0.1', int(port), timeout=timeout)
    try:
        conn.request('GET', '/health')
        resp = conn.getresponse()
        body = resp.read(65537)
        if resp.status != 200 or len(body) > 65536:
            return False
        data = json.loads(body)
        return isinstance(data, dict) and data.get('status') == 'ok'
    except Exception:
        return False
    finally:
        conn.close()


def terminate_child(child, grace_seconds=10.0):
    if child is None or child.poll() is not None:
        return
    try:
        child.terminate()
        child.wait(timeout=grace_seconds)
    except subprocess.TimeoutExpired:
        child.kill()
        child.wait(timeout=5.0)
    except Exception:
        pass


def supervise(command, port, stop_event, logger, *,
              poll_interval=10.0, startup_timeout=90.0, failure_threshold=3,
              base_backoff=2.0, max_backoff=30.0, max_restarts=10,
              popen=subprocess.Popen, health_fn=probe_router_health,
              clock=time.monotonic):
    """Run supervised loop until stop_event is set or max_restarts is exhausted."""
    if not command or not isinstance(command, list):
        raise ValueError('Non-empty command list required')
    if not 1 <= int(port) <= 65535:
        raise ValueError('Invalid loopback port')
    if not 1 <= failure_threshold <= 20:
        raise ValueError('Invalid failure threshold')

    emit(logger, 'watchdog_started', port=int(port))
    restarts = 0
    child = None
    try:
        while not stop_event.is_set():
            child = popen(command, stdin=subprocess.DEVNULL)
            emit(logger, 'router_started', port=int(port), attempt=restarts)

            # Wait for startup readiness or early crash
            ready = False
            deadline = clock() + startup_timeout
            while not stop_event.is_set() and clock() < deadline:
                if child.poll() is not None:
                    break
                if health_fn(port):
                    ready = True
                    emit(logger, 'router_ready', port=int(port), attempt=restarts)
                    break
                if stop_event.wait(min(1.0, poll_interval)):
                    break

            consecutive_failures = 0 if ready else failure_threshold
            while ready and not stop_event.is_set():
                if child.poll() is not None:
                    break
                if stop_event.wait(poll_interval):
                    break
                if child.poll() is not None:
                    break
                if health_fn(port):
                    consecutive_failures = 0
                else:
                    consecutive_failures += 1
                    emit(logger, 'router_unhealthy', port=int(port), consecutiveFailures=consecutive_failures)
                    if consecutive_failures >= failure_threshold:
                        break

            if stop_event.is_set():
                break

            code = child.poll()
            if code is not None:
                emit(logger, 'router_exited', port=int(port), exitCode=int(code))
            else:
                terminate_child(child)
                emit(logger, 'router_exited', port=int(port), exitCode=child.poll())

            restarts += 1
            if restarts > max_restarts:
                emit(logger, 'watchdog_exhausted', port=int(port), attempt=restarts)
                return False

            backoff = min(max_backoff, base_backoff * (2 ** (restarts - 1)))
            emit(logger, 'router_restarting', port=int(port), attempt=restarts, backoffSeconds=round(backoff, 2))
            if stop_event.wait(backoff):
                break
        return True
    finally:
        terminate_child(child)
        emit(logger, 'watchdog_stopped', port=int(port))


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--port', type=int, default=18129)
    parser.add_argument('--log', type=Path, default=Path.home() / 'apps/yangbin-ai-agent/logs/router-watchdog.jsonl')
    parser.add_argument('--poll-interval', type=float, default=15.0)
    parser.add_argument('--startup-timeout', type=float, default=90.0)
    parser.add_argument('--failure-threshold', type=int, default=3)
    parser.add_argument('--max-restarts', type=int, default=20)
    parser.add_argument('command', nargs=argparse.REMAINDER)
    args = parser.parse_args(argv)
    cmd = list(args.command)
    if cmd and cmd[0] == '--':
        cmd = cmd[1:]
    if not cmd:
        parser.error('Provide router command after --')

    logger, handler = build_logger(args.log)
    stop_event = threading.Event()
    prior = {}
    try:
        for sig in (signal.SIGTERM, signal.SIGINT):
            prior[sig] = signal.signal(sig, lambda *_: stop_event.set())
        ok = supervise(
            cmd, args.port, stop_event, logger,
            poll_interval=args.poll_interval,
            startup_timeout=args.startup_timeout,
            failure_threshold=args.failure_threshold,
            max_restarts=args.max_restarts,
        )
        return 0 if ok else 1
    finally:
        for sig, fn in prior.items():
            signal.signal(sig, fn)
        handler.close()


if __name__ == '__main__':
    raise SystemExit(main())
