"""Offline topology, explicit loopback probes and a disposable three-process drill."""
import argparse
import concurrent.futures as futures
import http.client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import math
import os
from pathlib import Path
import re
import socket
import subprocess
import sys
import tempfile
import threading
import time


ROLES = ('router', 'parser', 'reranker')
DEFAULTS = {role: f'http://127.0.0.1:{18129 + i}' for i, role in enumerate(ROLES)}
ENDPOINT = re.compile(r'http://(?:127\.0\.0\.1|localhost):([1-9][0-9]{0,4})(?:/health|/)?')


def port_of(endpoint):
    match = ENDPOINT.fullmatch(endpoint) if isinstance(endpoint, str) else None
    if not match or int(match[1]) > 65535:
        raise ValueError('invalid loopback endpoint')
    return int(match[1])


def plan(endpoints):
    if not endpoints or set(endpoints) - set(ROLES):
        raise ValueError('invalid roles')
    nodes = []
    used = set()
    for name in ROLES:
        if name in endpoints:
            port = port_of(endpoints[name])
            if port in used:
                raise ValueError('port collision')
            used.add(port)
            nodes.append({'role': name, 'health': f'http://127.0.0.1:{port}/health'})
    return {'valid': True, 'startup': nodes, 'shutdown': [n['role'] for n in reversed(nodes)]}


def percentile(values, p):
    if not values or not 0 < p <= 100:
        raise ValueError('invalid percentile')
    return sorted(values)[math.ceil(len(values) * p / 100) - 1]


def _interrupt(sock):
    try:
        sock.shutdown(socket.SHUT_RDWR)
    except OSError:
        pass


def probe(endpoint, timeout=1., *, inference=False):
    port = port_of(endpoint)
    if not 0 < timeout <= 5:
        raise ValueError('invalid timeout')
    # Pin the socket even for localhost. No redirects, proxy discovery or ambient auth.
    conn = http.client.HTTPConnection('127.0.0.1', port, timeout=timeout)
    start = time.perf_counter()
    timer = None
    ok = False
    try:
        conn.connect()
        # Per-read timeouts alone do not bound a slowly trickling response.
        timer = threading.Timer(max(0, timeout - (time.perf_counter() - start)), _interrupt, (conn.sock,))
        timer.daemon = True
        timer.start()
        conn.request('GET', '/infer' if inference else '/health', headers={'Connection': 'close'})
        with conn.getresponse() as reply:
            if reply.status == 200:
                body = reply.read(16385)
                if len(body) <= 16384:
                    payload = json.loads(body)
                    ok = isinstance(payload, dict) and payload.get('status') == 'ok'
    except (OSError, http.client.HTTPException, ValueError, RecursionError):
        pass  # Never include an exception, response body or headers in telemetry.
    finally:
        if timer:
            timer.cancel()
        conn.close()
    elapsed = time.perf_counter() - start
    return {'ok': ok and elapsed <= timeout, 'latencyMs': round(elapsed * 1000, 3)}


def health(endpoints, timeout=1.):
    nodes = plan(endpoints)['startup']  # Validate the entire topology before making any connection.
    with futures.ThreadPoolExecutor(max_workers=len(nodes)) as pool:
        jobs = {n['role']: pool.submit(probe, n['health'], timeout) for n in nodes}
        results = {name: job.result() for name, job in jobs.items()}
    return {'ok': all(r['ok'] for r in results.values()), 'services': results}


class Circuit:
    """Per-role breaker for the drill. One half-open trial after cooldown."""
    def __init__(self, threshold=2, cooldown=30., clock=time.monotonic):
        self.threshold, self.cooldown, self.clock = threshold, cooldown, clock
        self.failures = 0
        self.retry_at = 0

    def call(self, endpoint):
        if self.clock() < self.retry_at:
            return 'short_circuit'
        if probe(endpoint)['ok']:
            self.failures = self.retry_at = 0
            return 'ok'
        self.failures += 1
        if self.failures >= self.threshold:
            self.retry_at = self.clock() + self.cooldown
        return 'failed'


def _stub(directory, role):
    failed = threading.Event()

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def do_GET(self):
            ok = self.path in ('/health', '/infer') and not failed.is_set()
            data = b'{"status":"ok"}' if ok else b'{"status":"down"}'
            self.send_response(200 if ok else 503)
            self.send_header('Content-Type', 'application/json')
            self.send_header('Content-Length', str(len(data)))
            self.end_headers()
            self.wfile.write(data)

    with ThreadingHTTPServer(('127.0.0.1', 0), Handler) as server:
        worker = threading.Thread(target=server.serve_forever, args=(.02,), daemon=True)
        worker.start()
        ready = directory / role
        staging = ready.with_suffix('.tmp')
        staging.write_text(str(server.server_port), encoding='ascii')
        staging.replace(ready)
        try:
            for line in sys.stdin:  # EOF also shuts down if the parent disappears.
                if line.strip() == 'fault':
                    failed.set()
                    ready.with_suffix('.failed').touch()
                else:
                    break
        finally:
            server.shutdown()
            worker.join()


def _wait_for(path, child, deadline):
    while not path.exists():
        if child.poll() is not None or time.monotonic() >= deadline:
            raise RuntimeError('stub not ready')
        time.sleep(.01)


def _stop(children):
    for child in reversed(list(children.values())):
        try:
            child.stdin.close()
        except OSError:
            pass
    forced = []
    for role, child in children.items():
        try:
            child.wait(timeout=3)
        except subprocess.TimeoutExpired:
            forced.append(role)
            child.kill()
            child.wait(timeout=3)
    return {'exitCodes': {role: child.poll() for role, child in children.items()},
            'forced': forced, 'residualProcesses': sum(c.poll() is None for c in children.values())}


def _load(endpoints, rounds, workers):
    def request(role):
        return role, probe(endpoints[role], inference=True)

    start = time.perf_counter()
    with futures.ThreadPoolExecutor(max_workers=workers) as pool:
        rows = list(pool.map(request, ROLES * rounds))
    elapsed = time.perf_counter() - start
    good = [r['latencyMs'] for _, r in rows if r['ok']]
    def summary(values):
        return {'successful': len(values), 'p50Ms': percentile(values, 50) if values else None,
                'p95Ms': percentile(values, 95) if values else None}
    return {**summary(good), 'requests': len(rows), 'workers': workers,
            'throughputRps': round(len(good) / elapsed, 2),
            'byRole': {role: summary([r['latencyMs'] for name, r in rows if name == role and r['ok']])
                       for role in ROLES}}


def rehearsal(rounds=20, workers=6):
    if not 1 <= rounds <= 1000 or not 1 <= workers <= 16:
        raise ValueError('invalid load')
    children = {}
    report = {'mode': 'loopback-stubs', 'ok': False}
    with tempfile.TemporaryDirectory(prefix='sidecars-') as folder:
        directory = Path(folder)
        try:
            for role in ROLES:
                children[role] = subprocess.Popen(
                    [sys.executable, '-I', '-S', '-B', str(Path(__file__).resolve()), '_stub', folder, role],
                    stdin=subprocess.PIPE, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                    env={k: os.environ[k] for k in ('SystemRoot', 'WINDIR') if k in os.environ},
                    creationflags=subprocess.CREATE_NO_WINDOW if os.name == 'nt' else 0)
            endpoints = {}
            deadline = time.monotonic() + 10
            for role, child in children.items():
                path = directory / role
                _wait_for(path, child, deadline)
                endpoints[role] = 'http://127.0.0.1:' + path.read_text(encoding='ascii')
            report['ready'] = health(endpoints)
            if not report['ready']['ok']:
                raise RuntimeError('failed readiness')
            load = report['load'] = _load(endpoints, rounds, workers)
            parser = children['parser']
            parser.stdin.write(b'fault\n')
            parser.stdin.flush()
            _wait_for(directory / 'parser.failed', parser, time.monotonic() + 3)
            circuits = {role: Circuit() for role in ROLES}
            states = {role: [circuits[role].call(endpoints[role]) for _ in range(3)] for role in ROLES}
            report['fault'] = states
            report['ok'] = (load['successful'] == load['requests'] and
                            states['parser'] == ['failed', 'failed', 'short_circuit'] and
                            states['router'] == states['reranker'] == ['ok'] * 3)
        except (OSError, RuntimeError, ValueError, subprocess.SubprocessError):
            report['error'] = 'rehearsal failed'
        finally:
            stop = report['shutdown'] = _stop(children)
            report['ok'] &= not stop['forced'] and not stop['residualProcesses'] and not any(stop['exitCodes'].values())
    return report


class Parser(argparse.ArgumentParser):
    def error(self, message):
        self.exit(2, '{"valid":false,"error":"invalid arguments"}\n')


def main(argv=None):
    cli = Parser(allow_abbrev=False)
    commands = cli.add_subparsers(dest='action', required=True)
    for name in ('plan', 'health'):
        sub = commands.add_parser(name, allow_abbrev=False)
        for role in ROLES:
            sub.add_argument('--' + role)
        if name == 'health':
            sub.add_argument('--timeout-ms', type=int, default=1000)
    drill = commands.add_parser('rehearsal')
    drill.add_argument('--out', type=Path, default=Path('target/v100-iter03-sidecar-rehearsal.json'))
    args = cli.parse_args(argv)
    try:
        if args.action == 'rehearsal':
            data = rehearsal()
            args.out.parent.mkdir(parents=True, exist_ok=True)
            args.out.write_text(json.dumps(data, indent=2, sort_keys=True) + '\n', encoding='utf8')
        else:
            endpoints = {k: vars(args)[k] for k in ROLES if vars(args)[k] is not None}
            data = plan({**DEFAULTS, **endpoints}) if args.action == 'plan' else health(endpoints, args.timeout_ms / 1000)
    except (ValueError, OverflowError, OSError, subprocess.SubprocessError):
        print(json.dumps({'valid': False, 'error': 'invalid configuration or local I/O failure'}))
        return 2
    print(json.dumps(data, sort_keys=True))
    return 0 if data.get('ok', True) else 1


if __name__ == '__main__':
    if len(sys.argv) == 4 and sys.argv[1] == '_stub' and sys.argv[3] in ROLES:
        _stub(Path(sys.argv[2]), sys.argv[3])
    else:
        sys.exit(main())
