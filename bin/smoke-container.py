#!/usr/bin/env python3
"""Verify a locally built image runs unprivileged and retains its control database."""

import argparse
import http.cookiejar
import json
import subprocess
import time
import urllib.error
import urllib.request
import uuid


def docker(*args):
    return subprocess.check_output(["docker", *args], text=True).strip()


def verify(image, engine):
    docker("run", "--rm", "--entrypoint", "sh", image,
           "-ec", 'test "$(id -u)" != 0')
    name = "llmgw-container-smoke-" + uuid.uuid4().hex[:12]
    volume = name + "-data"
    docker("volume", "create", volume)
    container = None
    try:
        for start in range(2):
            command = ["run", "--detach", "--name", name, "--read-only",
                       "--tmpfs", "/tmp:rw,exec,nosuid,nodev", "--cap-drop=ALL",
                       "--security-opt=no-new-privileges", "--publish", "127.0.0.1::8080",
                       "--mount", f"type=volume,source={volume},target=/app/data",
                       "--env", f"SPRING_PROFILES_ACTIVE={engine}",
                       "--env", "LLMGW_CONTROL_DB=/app/data/control.db"]
            if start == 0:
                command += ["--env", "LLMGW_ADMIN_USERNAME=container-admin",
                            "--env", "LLMGW_ADMIN_PASSWORD=synthetic-container-password"]
            container = docker(*command, image)
            binding = json.loads(docker("inspect", container))[0]["NetworkSettings"]["Ports"]["8080/tcp"][0]
            base = "http://127.0.0.1:" + binding["HostPort"]
            opener = urllib.request.build_opener(
                urllib.request.ProxyHandler({}),
                urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))
            deadline = time.monotonic() + 120
            while True:
                try:
                    request = urllib.request.Request(
                        base + "/control/login",
                        data=json.dumps({"username": "container-admin",
                                         "password": "synthetic-container-password"}).encode(),
                        headers={"Content-Type": "application/json"})
                    with opener.open(request, timeout=3) as response:
                        login = json.load(response)
                    assert login["csrfToken"], "login must issue CSRF token"
                    break
                except (OSError, urllib.error.URLError):
                    state = json.loads(docker("inspect", container))[0]["State"]
                    if not state["Running"] or time.monotonic() >= deadline:
                        raise RuntimeError(docker("logs", container))
                    time.sleep(0.5)
            with opener.open(base + "/control/session", timeout=5) as response:
                assert json.load(response)["account"]["username"] == "container-admin"
            with opener.open(base + "/actuator/health", timeout=5) as response:
                assert json.load(response)["status"] == "UP"
            for streaming in (False, True):
                request = urllib.request.Request(
                    base + "/v1/chat/completions",
                    data=json.dumps({"model": "qwen-plus", "stream": streaming,
                                     "messages": [{"role": "user", "content": "container probe"}]}).encode(),
                    headers={"Content-Type": "application/json", "Authorization": "Bearer sk-demo"})
                with opener.open(request, timeout=15) as response:
                    body = response.read()
                if streaming:
                    assert b"data: [DONE]" in body, "SSE must reach a complete terminal frame"
                else:
                    assert json.loads(body)["choices"], "non-streaming data plane must return a completion"
            docker("exec", container, "sh", "-ec", """
                test "$(id -u)" != 0
                test -w /app/data
                test ! -w /app/llmgw.jar
                test ! -w /app
                test ! -w /etc
                test -s /app/data/control.db
                test "$(stat -c %a /app/data)" = 700
                if touch /app/forbidden 2>/dev/null; then exit 1; fi
                if touch /etc/forbidden 2>/dev/null; then exit 1; fi
            """)
            if start == 0:
                docker("exec", container, "sh", "-ec", "printf persisted > /app/data/smoke-marker")
            else:
                assert docker("exec", container, "cat", "/app/data/smoke-marker") == "persisted"
            print(f"PASS {engine} start {start + 1}: non-root, readonly filesystem, login, JSON/SSE and persistent data", flush=True)
            docker("stop", "--time", "40", container)
            docker("rm", container)
            container = None
        print(f"PASS {engine}: administrator survives restart without bootstrap credentials", flush=True)
    finally:
        if container is not None:
            subprocess.run(["docker", "rm", "--force", container], check=False)
        subprocess.run(["docker", "volume", "rm", volume], check=True, stdout=subprocess.DEVNULL)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--image", required=True, help="locally built image to test")
    parser.add_argument("--engine", choices=["webflux", "vt"])
    args = parser.parse_args()
    for selected_engine in ([args.engine] if args.engine else ["webflux", "vt"]):
        verify(args.image, selected_engine)
