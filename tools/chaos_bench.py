"""Local-only GET benchmark. No proxy discovery, redirects, authentication or retries."""
import argparse
import concurrent.futures
import http.server
import json
import socket
import threading
import time
import urllib.parse
import urllib.request

HOST = '127.0.0.1'
OUT = 'target/v100-iter12-chaos-report.json'
EXPECTED = {'normal': 'ok', 'burst_429': 'http_429', 'timeout': 'timeout',
            'sse_disconnect': 'sse_incomplete', 'slow_consumer': 'ok'}
FIRST = b'data: part\n\n'
DONE = b'data: [DONE]\n\n'
LIMIT = 1024 * 1024


def validate_url(url):
    """Require the literal wire authority, not a hostname resolving to loopback."""
    if (not url or not url.isascii() or any(ord(c) <= 32 or ord(c) == 127 for c in url)
            or '\\' in url or '#' in url or not url.startswith('http://127.0.0.1:')):
        raise ValueError('expected http://127.0.0.1:<port>/path')
    parts = urllib.parse.urlsplit(url)
    if not parts.port or parts.netloc != f'{HOST}:{parts.port}' or parts.path.startswith('//'):
        raise ValueError('invalid loopback authority or path')
    return url


class Gateway(http.server.ThreadingHTTPServer):
    daemon_threads = False  # server_close joins even the handlers whose clients timed out
    block_on_close = True
    request_queue_size = 64

    def __init__(self, count):
        self.lock = threading.Lock()
        self.connections = set()
        self.acks = [threading.Event() for _ in range(count)]
        self.recovered = {name: threading.Event() for name in EXPECTED}
        self.retry_at = 0
        super().__init__((HOST, 0), Handler)

    def get_request(self):
        sock, addr = super().get_request()
        sock.settimeout(2)
        with self.lock:
            self.connections.add(sock)
        return sock, addr

    def close_request(self, request):
        super().close_request(request)
        with self.lock:
            if request.fileno() == -1:
                self.connections.discard(request)


class Handler(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        try:
            self.respond()
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, TimeoutError):
            pass

    def respond(self):
        parts = self.path.strip('/').split('/')
        if len(parts) != 2 or parts[0] not in EXPECTED or not parts[1].isdigit():
            self.send_error(404)
            return
        scenario, index = parts
        recovering = self.server.recovered[scenario].is_set()
        if scenario == 'burst_429' and (not recovering or time.monotonic() < self.server.retry_at):
            with self.server.lock:
                self.server.retry_at = time.monotonic() + 1
            self.send_response(429)
            self.send_header('Retry-After', '1')
            self.end_headers()
            return
        self.send_response(200)
        stream = scenario in ('sse_disconnect', 'slow_consumer')
        self.send_header('Content-Type', 'text/event-stream' if stream else 'application/json')
        self.end_headers()
        if scenario == 'timeout' and not recovering:
            time.sleep(.55)  # stall the body after a real HTTP response header
        if not stream:
            self.wfile.write(b'{"ok":true}')
            return
        self.wfile.write(FIRST)
        if recovering:
            self.wfile.write(DONE)
            return
        if scenario == 'sse_disconnect':
            self.connection.shutdown(socket.SHUT_WR)  # EOF before the terminal SSE event
            return
        # Simulated one-frame credit: the producer cannot finish until the slow reader consumes.
        if int(index) < len(self.server.acks) and self.server.acks[int(index)].wait(2):
            self.wfile.write(DONE)


def read_result(response, scenario, ack):
    if response.status != 200 and (scenario != 'target' or not 200 <= response.status < 300):
        if scenario == 'burst_429' and response.headers.get('Retry-After') != '1':
            return 'invalid_retry_after'
        return f'http_{response.status}'
    if scenario == 'timeout':
        try:
            response.read(1)
        except TimeoutError:
            return 'timeout'
        return 'missing_timeout'
    if scenario == 'recovered_stream':
        return 'ok' if response.read(128) == FIRST + DONE else 'bad_terminal'
    if ack is not None:
        if response.read(len(FIRST)) != FIRST:
            return 'bad_frame'
        time.sleep(.025)
        ack.set()
        return 'ok' if response.read(128) == DONE else 'bad_terminal'
    data = response.read(LIMIT + 1)
    if len(data) > LIMIT:
        return 'body_limit'
    if response.headers.get_content_type() == 'text/event-stream':
        if data == FIRST:
            return 'sse_incomplete'
        return 'ok' if data.rstrip().endswith(b'data: [DONE]') else 'bad_terminal'
    if scenario != 'target' and data != b'{"ok":true}':
        return 'bad_body'
    return 'ok'


def probe(url, scenario='target', ack=None):
    validate_url(url)
    # A bare director has no redirect, file, FTP, proxy or HTTP-error handlers.
    opener = urllib.request.OpenerDirector()
    opener.add_handler(urllib.request.HTTPHandler())
    start = time.perf_counter()
    response = None
    try:
        with opener.open(url, timeout=.2 if scenario == 'timeout' else 2) as response:
            result = read_result(response, scenario, ack)
    except (OSError, http.client.HTTPException):
        result = 'transport_error'  # connection errors are NOT successful timeout injections
    return result, (time.perf_counter() - start) * 1000, int(response is not None and not response.closed)


def statistics(samples, seconds):
    """Nearest rank, all attempts; effective RPS excludes errors but includes recovery GETs."""
    values = sorted(ms for _, ms, _ in samples)
    count = len(values)
    successes = sum(result == 'ok' for result, _, _ in samples)
    return {'total_requests': count, 'successful_requests': successes,
            'effective_rps': round(successes / seconds, 3) if seconds > 0 else 0,
            'latency_ms': {f'p{p}': round(values[(count * p - 1) // 100], 3) if count else None
                           for p in (50, 95, 99)}}


def summarize(batch, expected, recovery):
    counts = {}
    for outcome, _, _ in batch:
        counts[outcome] = counts.get(outcome, 0) + 1
    recovered = sum(result == 'ok' for result, _, _ in recovery)
    return {'requests': len(batch), 'outcomes': counts, 'expected_outcome': expected,
            'expected_error_rate': float(expected != 'ok') if expected else None,
            'observed_error_rate': 1 - counts.get('ok', 0) / len(batch),
            'recovery_requests': len(recovery), 'recovery_successes': recovered,
            'recovery_success_rate': recovered / len(recovery) if recovery else None}


def port_closed(port):
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as check:
        check.settimeout(.2)
        return check.connect_ex((HOST, port)) != 0


def run(mode='rehearsal', url=None, requests=8, concurrency=8):
    if not 1 <= concurrency <= 32 or not 1 <= requests <= (32 if mode == 'rehearsal' else 1000):
        raise ValueError('concurrency 1..32; requests 1..32 per rehearsal scenario or 1..1000 for target')
    if mode == 'target':
        validate_url(url)
    elif mode != 'rehearsal' or url is not None:
        raise ValueError('only target accepts --url')
    baseline = threading.active_count()
    started = time.perf_counter()
    server = None
    scenarios, samples = {}, []
    if mode == 'rehearsal':
        server = Gateway(requests)
        port = server.server_port
        url = f'http://{HOST}:{port}'
        thread = threading.Thread(target=server.serve_forever, args=(.01,), name='chaos-gateway')
        thread.start()
    try:
        with concurrent.futures.ThreadPoolExecutor(max_workers=concurrency, thread_name_prefix='chaos-get') as pool:
            measure_start = time.perf_counter()
            for name, expected in (EXPECTED if server else {'target': None}).items():
                urls = [f'{url}/{name}/{i}' for i in range(requests)] if server else [url] * requests
                acks = server.acks if name == 'slow_consumer' else [None] * requests
                batch = list(pool.map(probe, urls, [name] * requests, acks))
                recovery = []
                if server:
                    if name == 'burst_429':
                        time.sleep(max(0, server.retry_at - time.monotonic()))
                    # Lift the fault, then exercise the same URLs and validate the healthy protocol.
                    server.recovered[name].set()
                    healthy = 'recovered_stream' if name in ('sse_disconnect', 'slow_consumer') else 'normal'
                    recovery = list(pool.map(probe, urls, [healthy] * requests))
                scenarios[name] = summarize(batch, expected, recovery)
                samples.extend(batch)
                samples.extend(recovery)
            seconds = time.perf_counter() - measure_start
    finally:
        if server:
            server.shutdown()
            thread.join()
            server.server_close()
    report = {'mode': mode, 'concurrency': concurrency, 'scenarios': scenarios,
              'measurement_seconds': round(seconds, 6), **statistics(samples, seconds),
              'thread_leak_delta': threading.active_count() - baseline,
              'unclosed_connections': sum(n for _, _, n in samples) + (len(server.connections) if server else 0),
              'gateway_port': port if server else None, 'port_closed': (server.fileno() == -1 and port_closed(port)) if server else None,
              'limitations': ('rehearsal 仅测本机 loopback 故障注入模拟吞吐，慢读采用应用层单帧确认；'
                              if server else 'target 仅测指定本机 GET，不注入故障或自动重试；') +
                             '不等价于生产公网/云端多机 SLA。'}
    report['elapsed_seconds'] = round(time.perf_counter() - started, 6)
    clean = report['thread_leak_delta'] == report['unclosed_connections'] == 0
    if server:
        matched = all(row['outcomes'] == {row['expected_outcome']: requests}
                      and row['recovery_success_rate'] == 1 for row in scenarios.values())
        report['passed'] = clean and matched and report['port_closed'] and report['elapsed_seconds'] < 15
    else:
        report['passed'] = clean and report['successful_requests'] == requests
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--mode', choices=('rehearsal', 'target'), default='rehearsal')
    parser.add_argument('--url')
    parser.add_argument('--requests', type=int, default=8, help='per phase per scenario, or total in target mode')
    parser.add_argument('--concurrency', type=int, default=8)
    parser.add_argument('--out', default=OUT)
    args = parser.parse_args()
    try:
        report = run(args.mode, args.url, args.requests, args.concurrency)
    except ValueError as exc:
        parser.error(str(exc))
    text = json.dumps(report, ensure_ascii=False, indent=2)
    with open(args.out, 'w', encoding='utf-8') as output:
        output.write(text + '\n')
    print(json.dumps(report))
    return 0 if report['passed'] else 1


if __name__ == '__main__':
    raise SystemExit(main())
