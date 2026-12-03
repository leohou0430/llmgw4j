#!/usr/bin/env python3
"""Both engines must share retry classification and the logical-call deadline."""
import argparse
from collections import Counter
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import socket
import subprocess
import tempfile
import threading
import time
import urllib.error
import urllib.request

ROOT = Path(__file__).resolve().parents[1]


def verify(artifact, engine, binary=False):
    counts = Counter()
    counts_lock = threading.Lock()

    class Upstream(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def do_POST(self):
            body = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
            case = body['messages'][0]['content']
            backup = self.path.startswith('/backup/')
            key = (case, body.get('stream', False), backup)
            with counts_lock:
                counts[key] += 1
                ordinal = counts[key]
            status = 200
            if case == 'deadline' or (case == 'rate-limit' and ordinal == 1 and not backup):
                status = 429
            elif case == 'overflow' and not backup:
                status = 400
            if status != 200:
                data = json.dumps({'error': {'message': 'context_length_exceeded' if status == 400 else 'limited'}}).encode()
            elif body.get('stream'):
                data = b'data: {"choices":[{"delta":{"content":"ok"}}]}\n\ndata: [DONE]\n\n'
            else:
                data = b'{"choices":[{"message":{"content":"ok"}}],"usage":{"prompt_tokens":1,"completion_tokens":1}}'
            self.send_response(status)
            self.send_header('Content-Type', 'text/event-stream' if status == 200 and body.get('stream') else 'application/json')
            self.send_header('Content-Length', str(len(data)))
            if status == 429:
                self.send_header('Retry-After', '5' if case == 'deadline' else '0')
            self.end_headers()
            self.wfile.write(data)

    upstream = ThreadingHTTPServer(('127.0.0.1', 0), Upstream)
    threading.Thread(target=upstream.serve_forever, daemon=True).start()
    with socket.socket() as listener:
        listener.bind(('127.0.0.1', 0))
        port = listener.getsockname()[1]
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    failures = []
    with tempfile.TemporaryDirectory(prefix='llmgw-retry-contract-') as folder:
        command = [str(artifact)] if binary else ['java', '-jar', str(artifact)]
        command += [f'--spring.profiles.active={engine}', f'--server.port={port}',
                    '--server.address=127.0.0.1', '--gateway.production=false', '--gateway.mock.enabled=false',
                    '--gateway.upstream.retry.attempts=2', '--gateway.upstream.retry.backoff-base-ms=0',
                    '--gateway.upstream.retry.backoff-max-ms=0', '--gateway.upstream.total-deadline-ms=2000',
                    '--gateway.upstream.timeout-ms=10000', '--gateway.governance.circuit-failure-threshold=0',
                    '--gateway.routes[0].id=primary', '--gateway.routes[0].model=*',
                    f'--gateway.routes[0].target-url=http://127.0.0.1:{upstream.server_port}/primary/v1',
                    '--gateway.routes[0].fallbacks[0]=backup', '--gateway.routes[1].id=backup',
                    '--gateway.routes[1].model=__fallback_only__',
                    f'--gateway.routes[1].target-url=http://127.0.0.1:{upstream.server_port}/backup/v1']
        log_path = Path(folder) / 'gateway.log'
        process = None
        try:
            with log_path.open('w') as log:
                process = subprocess.Popen(command, cwd=folder, stdout=log, stderr=subprocess.STDOUT)
            for _ in range(240):
                if process.poll() is not None:
                    raise RuntimeError('gateway exited: ' + log_path.read_text()[-4000:])
                try:
                    with opener.open(f'http://127.0.0.1:{port}/actuator/health', timeout=1) as response:
                        if response.status == 200:
                            break
                except OSError:
                    pass
                time.sleep(.25)
            else:
                raise RuntimeError('gateway startup timeout: ' + log_path.read_text()[-4000:])
            for case in ['deadline', 'rate-limit', 'overflow']:
                for stream in [False, True]:
                    payload = json.dumps({'model': 'm', 'stream': stream,
                                          'messages': [{'role': 'user', 'content': case}]}).encode()
                    request = urllib.request.Request(f'http://127.0.0.1:{port}/v1/chat/completions', data=payload,
                        headers={'Content-Type': 'application/json', 'Authorization': 'Bearer sk-demo'})
                    started = time.monotonic()
                    try:
                        response = opener.open(request, timeout=12)
                    except urllib.error.HTTPError as error:
                        response = error
                    with response:
                        status, body = response.status, response.read()
                    elapsed = time.monotonic() - started
                    primary = counts[(case, stream, False)]
                    backup = counts[(case, stream, True)]
                    if case == 'deadline':
                        good = status == 504 and elapsed < 2.5 and primary == 1 and backup == 0
                    else:
                        good = (status == 200 and (b'data: [DONE]' in body if stream else b'"ok"' in body)
                                and (primary, backup) == ((2, 0) if case == 'rate-limit' else (1, 1)))
                    result = {'engine': engine, 'case': case, 'stream': stream, 'status': status,
                              'elapsed_ms': round(elapsed * 1000), 'primary': primary, 'backup': backup}
                    print(('PASS ' if good else 'FAIL ') + json.dumps(result), flush=True)
                    if not good:
                        failures.append((result, body.decode(errors='replace')))
        finally:
            if process is not None:
                process.terminate()
                try:
                    process.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait()
            upstream.shutdown()
            upstream.server_close()
    assert not failures, failures


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--jar', type=Path, default=Path(os.environ.get(
        'LLMGW_TEST_JAR', ROOT / 'llmgw-app/target/llmgw-app-0.5.1.jar')))
    parser.add_argument('--binary', type=Path)
    parser.add_argument('--engine', choices=['webflux', 'vt'])
    args = parser.parse_args()
    artifact = (args.binary or args.jar).resolve()
    for engine in ([args.engine] if args.engine else ['webflux', 'vt']):
        verify(artifact, engine, bool(args.binary))
