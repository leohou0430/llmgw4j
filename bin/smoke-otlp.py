#!/usr/bin/env python3
"""Check actual OTLP/HTTP delivery on both engines of an -Potel application."""
import http.server
import json
import os
from pathlib import Path
import socket
import subprocess
import tempfile
import threading
import time
import urllib.request


def port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def verify(engine, jar):
    models = {False: b"otel-json-check", True: b"otel-sse-check"}
    received = {stream: threading.Event() for stream in models}

    class Collector(http.server.BaseHTTPRequestHandler):
        def do_POST(self):
            body = self.rfile.read(int(self.headers.get("Content-Length", 0)))
            if (self.path == "/v1/traces" and self.headers.get_content_type() == "application/x-protobuf"
                    and b"/v1/chat/completions" in body and b"llmgw" in body):
                print(engine, "OTLP bytes", len(body), "model tag", b"gen_ai.request.model" in body)
                if all(field in body for field in (
                        b"gen_ai.request.model", b"gen_ai.usage.input_tokens",
                        b"gen_ai.usage.output_tokens", b"gen_ai.usage.source")):
                    for stream, model in models.items():
                        if model in body:
                            received[stream].set()
            self.send_response(200)
            self.send_header("Content-Type", "application/x-protobuf")
            self.end_headers()

    with tempfile.TemporaryDirectory() as folder, http.server.HTTPServer(("127.0.0.1", 0), Collector) as server:
        web, mock = port(), port()
        while mock == web:
            mock = port()
        env = dict(os.environ, LLMGW_CONTROL_DB=str(Path(folder) / "db"))
        env.pop("DASHSCOPE_API_KEY", None)
        command = ["java", "-jar", str(jar), f"--spring.profiles.active={engine}",
                   "--server.address=127.0.0.1", f"--server.port={web}", f"--gateway.mock.port={mock}",
                   f"--gateway.routes[0].target-url=http://127.0.0.1:{mock}/mock/v1",
                   f"--gateway.upstream.base-url=http://127.0.0.1:{mock}/mock/v1",
                   "--management.tracing.sampling.probability=1.0",
                   f"--management.opentelemetry.tracing.export.otlp.endpoint=http://127.0.0.1:{server.server_port}/v1/traces"]
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        threading.Thread(target=server.serve_forever, daemon=True).start()
        proc = subprocess.Popen(command, cwd=folder, env=env)
        try:
            base = f"http://127.0.0.1:{web}"
            deadline = time.monotonic() + 120
            while proc.poll() is None and time.monotonic() < deadline:
                try:
                    with opener.open(base + "/actuator/health", timeout=3) as response:
                        if response.status == 200:
                            break
                except OSError:
                    time.sleep(0.5)
            else:
                raise RuntimeError(f"{engine}: gateway did not start")
            for stream, model in models.items():
                body = {"model": model.decode(), "stream": stream,
                        "messages": [{"role": "user", "content": "test"}]}
                request = urllib.request.Request(base + "/v1/chat/completions", data=json.dumps(body).encode(),
                                                 headers={"Authorization": "Bearer sk-demo",
                                                          "Content-Type": "application/json"})
                with opener.open(request, timeout=30) as response:
                    if stream:
                        if b"[DONE]" not in response.read():
                            raise AssertionError("incomplete SSE response")
                    elif not json.load(response)["choices"]:
                        raise AssertionError("empty completion")
                if not received[stream].wait(25):
                    raise AssertionError(f"{engine}: missing chat trace or usage fields for {model!r}")
        finally:
            proc.terminate()
            try:
                proc.wait(40)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()
            server.shutdown()


if __name__ == "__main__":
    default = Path(__file__).resolve().parents[1] / "llmgw-app/target/llmgw-app.jar"
    for profile in ("vt", "webflux"):
        verify(profile, Path(os.environ.get("LLMGW_TEST_JAR", default)).resolve())
