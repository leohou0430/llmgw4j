#!/usr/bin/env python3
"""Exercise HS256 JWT claim checks through both real data planes and a local mock."""
import argparse
import base64
import hashlib
import http.server
import threading
import hmac
import json
import os
from pathlib import Path
import socket
import sqlite3
import subprocess
import tempfile
import time
import urllib.error
import urllib.request

ROOT = Path(__file__).resolve().parents[1]
SECRET = b'jwt-smoke-only-secret'
MODEL = 'qwen-plus'
RECHARGE = 10_000_000


def seed_billing(database):
    now = int(time.time() * 1000)
    with sqlite3.connect(database, timeout=10) as conn:
        conn.execute("INSERT INTO price_version (model, version, input_nano_per_million,"
                     " output_nano_per_million, nano_per_image, nano_per_task, nano_per_second, frozen_at)"
                     " VALUES (?,1,1000000,2000000,0,0,0,?)", (MODEL, now))
        for tenant, project in [('tenant-a', 'project-a'), ('tenant-b', 'project-b'),
                                ('static-smoke', 'static-project')]:
            conn.execute("INSERT INTO billing_account (tenant_id, currency, balance_nano,"
                         " overdraft_nano, carry_nano, updated_at) VALUES (?,'CNY',?,0,0,?)",
                         (tenant, RECHARGE, now))
            conn.execute("INSERT INTO billing_recharge (id, tenant_id, amount_nano, voucher_no,"
                         " operator_id, kind, created_at) VALUES (?,?,?,?,'ops','recharge',?)",
                         ('rcg-' + tenant, tenant, RECHARGE, 'V-' + tenant, now))
            conn.execute("INSERT INTO token_quota (scope, quota) VALUES (?,?)",
                         ('project:' + str(len(tenant)) + ':' + tenant + project, 1_000_000))


def ledger_state(database):
    with sqlite3.connect(f'file:{database}?mode=ro', uri=True, timeout=5) as conn:
        balances = dict(conn.execute("SELECT tenant_id, balance_nano FROM billing_account"))
        reservations = conn.execute("SELECT tenant_id, project_id, status, settled_nano"
                                    " FROM billing_reservation ORDER BY created_at, id").fetchall()
    return balances, reservations


def port():
    with socket.socket() as listener:
        listener.bind(('127.0.0.1', 0))
        return listener.getsockname()[1]


def token(claims):
    encode = lambda value: base64.urlsafe_b64encode(json.dumps(value, separators=(',', ':')).encode()).rstrip(b'=')
    body = encode({'alg': 'HS256'}) + b'.' + encode(claims)
    return (body + b'.' + base64.urlsafe_b64encode(hmac.new(SECRET, body, hashlib.sha256).digest()).rstrip(b'=')).decode()


class LocalUpstream(http.server.BaseHTTPRequestHandler):
    def do_POST(self):
        request = json.loads(self.rfile.read(int(self.headers.get('Content-Length', 0))))
        if request.get('stream'):
            frames = [
                {'choices': [{'index': 0, 'delta': {'content': 'ok'}, 'finish_reason': None}]},
                {'choices': [{'index': 0, 'delta': {}, 'finish_reason': 'stop'}],
                 'usage': {'prompt_tokens': 1, 'completion_tokens': 1}},
            ]
            payload = (''.join('data: ' + json.dumps(frame) + '\n\n' for frame in frames) + 'data: [DONE]\n\n').encode()
            content_type = 'text/event-stream'
        else:
            payload = json.dumps({'choices': [{'message': {'role': 'assistant', 'content': 'ok'}, 'finish_reason': 'stop'}],
                                  'usage': {'prompt_tokens': 1, 'completion_tokens': 1}}).encode()
            content_type = 'application/json'
        self.send_response(200)
        self.send_header('Content-Type', content_type)
        self.send_header('Content-Length', str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def log_message(self, *args):
        pass


def verify(engine, jar, binary=False):
    # Keep the mock's port bound from allocation through the last request.
    mock = http.server.ThreadingHTTPServer(('127.0.0.1', 0), LocalUpstream)
    threading.Thread(target=mock.serve_forever, daemon=True).start()
    gateway_port, mock_port = port(), mock.server_port
    with tempfile.TemporaryDirectory(prefix='llmgw-jwt-auth-') as folder:
        database = str(Path(folder)/'control.db')
        log_path = Path(folder)/'gateway.log'
        command = ([str(jar)] if binary else ['java', '-jar', str(jar)]) + [
            f'--spring.profiles.active={engine}', f'--server.port={gateway_port}',
            '--server.address=127.0.0.1', '--gateway.production=false',
            '--gateway.billing.enabled=true', '--gateway.mock.enabled=false',
            f'--gateway.routes[0].target-url=http://127.0.0.1:{mock_port}/mock/v1',
            f'--gateway.auth.jwt-secret={SECRET.decode()}',
            '--gateway.auth.jwt-issuer=jwt-smoke', '--gateway.auth.jwt-audience=gateway',
            '--gateway.api-keys[0].id=static-smoke', '--gateway.api-keys[0].token=static-smoke-key',
            '--gateway.api-keys[0].metadata.llmgw.tenantId=static-smoke',
            '--gateway.api-keys[0].metadata.llmgw.projectId=static-project']
        with log_path.open('w') as log:
            process = subprocess.Popen(command, cwd=folder, stdout=log, stderr=subprocess.STDOUT,
                                       env={**os.environ, 'LLMGW_CONTROL_DB': database})
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))

        def request(path, signed=None, stream=False):
            data = None if signed is None else json.dumps({'model':'qwen-plus',
                'messages':[{'role':'user','content':'jwt smoke request'}],'stream':stream}).encode()
            headers = {'Content-Type':'application/json', 'X-LLMGW-No-Cache':'1'}
            if signed is not None:
                headers['Authorization'] = 'Bearer '+signed
            req = urllib.request.Request(f'http://127.0.0.1:{gateway_port}'+path, data=data, headers=headers)
            try:
                with opener.open(req, timeout=10) as response:
                    return response.status, response.read()
            except urllib.error.HTTPError as error:
                with error:
                    return error.code, error.read()

        try:
            deadline = time.monotonic()+45
            while time.monotonic()<deadline:
                if process.poll() is not None:
                    raise RuntimeError(log_path.read_text()[-3000:])
                try:
                    if request('/actuator/health')[0]==200:break
                except OSError:pass
                time.sleep(.25)
            else:raise RuntimeError('JWT gateway startup timeout')
            seed_billing(database)
            base = {'iss':'jwt-smoke','sub':'caller','exp':int(time.time())+600,'aud':'gateway',
                    'tenant_id':'tenant-a','project_id':'project-a'}
            for claims in [base,{**base,'aud':['other','gateway']}]:
                for stream in [False,True]:
                    status,body=request('/v1/chat/completions',token(claims),stream)
                    assert status==200,(engine,status,body[:100])
                    if stream:assert b'data: [DONE]' in body and b'event: error' not in body
            other_scope = {**base,'sub':'caller-b','tenant_id':'tenant-b','project_id':'project-b'}
            assert request('/v1/chat/completions',token(other_scope))[0]==200
            assert request('/v1/chat/completions','static-smoke-key')[0]==200
            expected = {'tenant-a':RECHARGE-4000, 'tenant-b':RECHARGE-1000,
                        'static-smoke':RECHARGE-1000}
            deadline = time.monotonic()+10
            while time.monotonic()<deadline:
                balances, reservations = ledger_state(database)
                if balances==expected and len(reservations)==6:break
                time.sleep(.1)
            assert balances==expected,(engine,balances,expected,reservations)
            assert len(reservations)==6 and all(row[2:] == ('settled',1000) for row in reservations),(engine,reservations)
            assert [row[:2] for row in reservations].count(('tenant-a','project-a'))==4
            assert [row[:2] for row in reservations].count(('tenant-b','project-b'))==1
            assert [row[:2] for row in reservations].count(('static-smoke','static-project'))==1

            before_rejections = ledger_state(database)
            invalid = [{**base,'aud':'other'},{k:v for k,v in base.items() if k!='aud'},
                {**base,'aud':['gateway',123]},{**base,'exp':None},{**base,'exp':'not-a-date'},
                {**base,'exp':int(time.time())},{**base,'nbf':'tomorrow'},
                {**base,'nbf':int(time.time())+600},{**base,'sub':123},
                {k:v for k,v in base.items() if k!='tenant_id'},
                {k:v for k,v in base.items() if k!='project_id'}]
            for name in ('tenant_id','project_id'):
                for value in (None,7,{},[], '', '   '):
                    invalid.append({**base,name:value})
            for claims in invalid:
                for stream in [False,True]:
                    status,_=request('/v1/chat/completions',token(claims),stream)
                    assert status==401,(engine,claims,status)
            assert request('/v1/chat/completions',token(base)+'.')[0]==401
            assert ledger_state(database)==before_rejections,'rejected JWT requests changed the ledger'
            print(f'PASS {engine}: JWT claims, scope attribution, settled billing and zero ledger drift on rejection',flush=True)
        finally:
            process.terminate()
            try:process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                process.kill();process.wait()
            mock.shutdown()
            mock.server_close()


if __name__=='__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--jar', type=Path, default=Path(os.environ.get(
        'LLMGW_TEST_JAR', ROOT/'llmgw-app/target/llmgw-app-0.5.0.jar')))
    parser.add_argument('--binary', type=Path)
    parser.add_argument('--engine', choices=['webflux','vt'])
    args = parser.parse_args()
    jar = (args.binary or args.jar).resolve()
    for engine in [args.engine] if args.engine else ['webflux','vt']:
        verify(engine, jar, bool(args.binary))
