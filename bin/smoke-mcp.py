#!/usr/bin/env python3
"""Exercise MCP admission, body bounds and forwarding through both real data planes."""
import argparse
import base64
import secrets
import http.client
import http.server
import json
import os
from pathlib import Path
import socket
import subprocess
import tempfile
import threading
import time

ROOT = Path(__file__).resolve().parents[1]
MAX_BODY = 512
KEY = 'mcp-smoke-key'
UPSTREAM_TOKEN = 'mcp-upstream-secret'


def port():
    with socket.socket() as listener:
        listener.bind(('127.0.0.1', 0))
        return listener.getsockname()[1]


def message():
    return json.dumps({
        'jsonrpc': '2.0',
        'id': 7,
        'method': 'tools/list',
        'params': {'_meta': {
            'io.modelcontextprotocol/protocolVersion': '2026-07-28',
            'io.modelcontextprotocol/clientCapabilities': {},
        }},
    }, separators=(',', ':')).encode()


class MockMcpServer(http.server.ThreadingHTTPServer):
    def __init__(self):
        super().__init__(('127.0.0.1', 0), MockMcpHandler)
        self.received = []
        self.lock = threading.Lock()


class MockMcpHandler(http.server.BaseHTTPRequestHandler):
    def read_body(self):
        if 'chunked' not in self.headers.get('Transfer-Encoding', '').lower():
            return self.rfile.read(int(self.headers.get('Content-Length', 0)))
        chunks = []
        while True:
            size = int(self.rfile.readline(8192).split(b';', 1)[0], 16)
            if size == 0:
                while self.rfile.readline(8192) not in (b'\r\n', b'\n', b''):
                    pass
                return b''.join(chunks)
            chunk = self.rfile.read(size)
            if len(chunk) != size or self.rfile.read(2) != b'\r\n':
                raise ValueError('invalid chunk framing')
            chunks.append(chunk)

    def do_POST(self):
        try:
            body = self.read_body()
            request = json.loads(body)
            with self.server.lock:
                self.server.received.append((self.path, body, dict(self.headers)))
            payload = json.dumps({'jsonrpc': '2.0', 'id': request['id'],
                                  'result': {'received': request}}).encode()
        except Exception as error:
            self.send_error(400, str(error))
            return
        self.send_response(200)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def log_message(self, *args):
        pass


def request(gateway_port, path, body, token=KEY, chunked=False, extra_headers=None):
    headers = {
        'Content-Type': 'application/json',
        'Accept': 'application/json',
        'Authorization': 'Bearer ' + token,
        'MCP-Protocol-Version': '2026-07-28',
        'Mcp-Method': 'tools/list',
    }
    try:
        parsed = json.loads(body)
        headers['Mcp-Method'] = parsed['method']
        if parsed['method'] in ('tools/call', 'prompts/get'):
            headers['Mcp-Name'] = parsed['params']['name']
    except (ValueError, KeyError, TypeError):
        pass
    headers.update(extra_headers or {})
    connection = http.client.HTTPConnection('127.0.0.1', gateway_port, timeout=10)
    try:
        payload = iter([body]) if chunked else body
        connection.request('POST', path, body=payload, headers=headers, encode_chunked=chunked)
        response = connection.getresponse()
        return response.status, response.read()
    finally:
        connection.close()


def verify(engine, artifact, binary):
    mock = MockMcpServer()
    threading.Thread(target=mock.serve_forever, daemon=True).start()
    gateway_port = port()
    with tempfile.TemporaryDirectory(prefix='llmgw-mcp-') as folder:
        database = str(Path(folder) / 'control.db')
        log_path = Path(folder) / 'gateway.log'
        command = ([str(artifact)] if binary else ['java', '-jar', str(artifact)]) + [
            f'--spring.profiles.active={engine}', f'--server.port={gateway_port}',
            '--server.address=127.0.0.1', '--gateway.production=false',
            '--gateway.mcp.enabled=true', f'--gateway.mcp.max-body-bytes={MAX_BODY}',
            '--gateway.mcp.upstream-timeout-ms=3000',
            f'--gateway.mcp.servers[0].name=tools',
            f'--gateway.mcp.servers[0].url=http://127.0.0.1:{mock.server_port}/mcp',
            f'--gateway.mcp.servers[0].credential={UPSTREAM_TOKEN}',
            '--gateway.mcp.rules[0].subject=mcp-smoke',
            '--gateway.mcp.rules[0].server=tools',
            '--gateway.mcp.servers[0].version=smoke-v1',
            '--gateway.mcp.rules[0].tool=refund',
            '--gateway.mcp.rules[0].action=require-approval',
            '--gateway.mcp.rules[1].subject=mcp-smoke',
            '--gateway.mcp.rules[1].server=tools',
            '--gateway.mcp.rules[1].tool=*',
            '--gateway.mcp.rules[1].action=allow',
            '--gateway.api-keys[0].id=mcp-smoke', f'--gateway.api-keys[0].token={KEY}',
            '--gateway.api-keys[0].metadata.llmgw.tenantId=tenant-1',
            '--gateway.api-keys[0].metadata.llmgw.projectId=project-1',
            '--gateway.api-keys[1].id=unattributed',
            '--gateway.api-keys[1].token=unattributed-key',
        ]
        with log_path.open('w') as log:
            process = subprocess.Popen(command, cwd=folder, stdout=log, stderr=subprocess.STDOUT,
                                       env={**os.environ, 'LLMGW_CONTROL_DB': database,
                                            'LLMGW_ADMIN_USERNAME': 'mcp-platform',
                                            'LLMGW_ADMIN_PASSWORD': 'mcp-smoke-admin-password',
                                            'LLMGW_ROOT_KEY': base64.b64encode(secrets.token_bytes(32)).decode()})
        try:
            deadline = time.monotonic() + 60
            while time.monotonic() < deadline:
                if process.poll() is not None:
                    raise RuntimeError(log_path.read_text()[-4000:])
                try:
                    connection = http.client.HTTPConnection('127.0.0.1', gateway_port, timeout=2)
                    try:
                        connection.request('GET', '/actuator/health')
                        response = connection.getresponse()
                        response.read()
                        if response.status == 200:
                            break
                    finally:
                        connection.close()
                except OSError:
                    pass
                time.sleep(.25)
            else:
                raise RuntimeError('MCP gateway startup timeout\n' + log_path.read_text()[-4000:])

            body = message()
            status, response = request(gateway_port, '/mcp/tools', body)
            assert status == 200, (engine, status, response)
            expected = {'jsonrpc': '2.0', 'id': 7, 'result': {'received': json.loads(body)}}
            assert json.loads(response) == expected, (engine, response)
            with mock.lock:
                received = list(mock.received)
            assert len(received) == 1, (engine, received)
            assert received[0][0] == '/mcp' and received[0][1] == body, (engine, received)
            headers = {name.lower(): value for name, value in received[0][2].items()}
            assert headers['authorization'] == 'Bearer ' + UPSTREAM_TOKEN

            for token in ('wrong-key', 'unattributed-key'):
                status, response = request(gateway_port, '/mcp/tools', body, token)
                assert status == 401, (engine, token, status, response)

            oversized = b'x' * (MAX_BODY + 1)
            for chunked in (False, True):
                status, response = request(gateway_port, '/mcp/tools', oversized, chunked=chunked)
                assert status == 413, (engine, chunked, status, response)
            with mock.lock:
                assert len(mock.received) == 1, (engine, 'rejected request reached upstream', mock.received)
            # The first administrator is seeded after the web health endpoint.
            cookie = ''
            csrf = ''

            def control(path, method='GET', body=None):
                nonlocal cookie, csrf
                connection = http.client.HTTPConnection('127.0.0.1', gateway_port, timeout=15)
                headers = {'Content-Type': 'application/json', 'Cookie': cookie, 'X-CSRF-Token': csrf}
                try:
                    connection.request(method, path, body=None if body is None else json.dumps(body), headers=headers)
                    response = connection.getresponse()
                    if response.getheader('Set-Cookie'):
                        cookie = response.getheader('Set-Cookie').split(';', 1)[0]
                    return response.status, json.loads(response.read())
                finally:
                    connection.close()

            for _ in range(40):
                status, login = control('/control/login', 'POST', {'username': 'mcp-platform', 'password': 'mcp-smoke-admin-password'})
                if status == 200:
                    csrf = login['csrfToken']
                    break
                assert status == 401, (engine, status, login)
                time.sleep(.25)
            else:
                raise AssertionError('MCP control administrator was not seeded')

            refund = json.loads(message())
            refund['method'] = 'tools/call'
            refund['params']['name'] = 'refund'
            refund['params']['arguments'] = {'amount': 7}
            refund_body = json.dumps(refund, separators=(',', ':')).encode()
            status, pending = request(gateway_port, '/mcp/tools', refund_body)
            assert status == 202, (engine, status, pending)
            pending = json.loads(pending)
            approval = pending['approvalId']
            approval_header = {'X-LLMGW-Approval-Id': approval}
            status, again = request(gateway_port, '/mcp/tools', refund_body, extra_headers=approval_header)
            assert status == 202 and json.loads(again)['approvalId'] == approval, (engine, status, again)
            status, detail = control(pending['approvalPath'])
            assert status == 200 and detail['state'] == 'PENDING', (engine, status, detail)
            status, listed = control('/control/approvals?tenantId=tenant-1')
            assert status == 200 and any(item['id'] == approval for item in listed['items']), (engine, status, listed)
            status, decision = control('/control/approvals/' + approval + '/decide', 'POST', {'approve': True, 'reason': 'smoke approval'})
            assert status == 200 and decision['state'] == 'APPROVED', (engine, status, decision)
            changed = json.loads(refund_body)
            changed['params']['arguments']['amount'] = 8
            status, denied = request(gateway_port, '/mcp/tools', json.dumps(changed).encode(), extra_headers=approval_header)
            assert status == 403, (engine, status, denied)
            status, result = request(gateway_port, '/mcp/tools', refund_body, extra_headers=approval_header)
            assert status == 200, (engine, status, result)
            status, duplicate = request(gateway_port, '/mcp/tools', refund_body, extra_headers=approval_header)
            assert status == 409, (engine, status, duplicate)
            with mock.lock:
                assert len(mock.received) == 2, (engine, 'approval must execute once', mock.received)
                assert 'x-llmgw-approval-id' not in {name.lower() for name in mock.received[-1][2]}, (engine, mock.received[-1])
            print(f'PASS {engine}: MCP forwarding, bounds, durable approval/list/read/decide/resubmit/exactly-one-execution', flush=True)
        finally:
            process.terminate()
            try:
                process.wait(timeout=35)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()
            mock.shutdown()
            mock.server_close()


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--jar', type=Path, default=Path(os.environ.get(
        'LLMGW_TEST_JAR', ROOT / 'llmgw-app/target/llmgw-app-0.5.1.jar')))
    parser.add_argument('--binary', type=Path)
    parser.add_argument('--engine', choices=['webflux', 'vt'])
    args = parser.parse_args()
    artifact = (args.binary or args.jar).resolve()
    for engine in [args.engine] if args.engine else ['webflux', 'vt']:
        verify(engine, artifact, bool(args.binary))
