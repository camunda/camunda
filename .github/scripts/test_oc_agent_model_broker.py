"""Tests for oc-agent-model-broker.py, the only way out of Claude Code's namespace.

Each request goes over a socket pair, with the TLS connection to the model
endpoint replaced by a local server that records what it got, so no test
leaves the machine.
"""

import importlib.util
import json
import re
import socket
import threading
from pathlib import Path

import pytest

SCRIPTS = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("oc_agent_model_broker", SCRIPTS / "oc-agent-model-broker.py")
broker = importlib.util.module_from_spec(spec)
spec.loader.exec_module(broker)

CALL = {"model": "claude-haiku-4-5", "max_tokens": 1, "messages": [{"role": "user", "content": "hi"}]}
ANSWER = b"HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok"


class Upstream:
    """Stands in for the endpoint: records one request, answers ANSWER."""

    def __init__(self):
        self.received = b""
        self.connected = False

    def connect(self):
        self.connected = True
        ours, theirs = socket.socketpair()

        def serve():
            with theirs:
                theirs.settimeout(5)
                while b"\r\n\r\n" not in self.received:
                    self.received += theirs.recv(65536)
                head, _, body = self.received.partition(b"\r\n\r\n")
                length = int(re.search(rb"Content-Length: (\d+)", head).group(1))
                while len(body) < length:
                    body += theirs.recv(65536)
                self.received = head + b"\r\n\r\n" + body
                theirs.sendall(ANSWER)

        threading.Thread(target=serve, daemon=True).start()
        return ours


def request(body=None, path="/v1/messages?beta=true", method="POST", headers=None, raw=None):
    if raw is not None:
        return raw
    data = json.dumps(CALL if body is None else body).encode() if not isinstance(body, bytes) else body
    lines = [f"{method} {path} HTTP/1.1", "Host: 127.0.0.1:3128", "content-type: application/json",
             f"x-api-key: {broker.PLACEHOLDER}", "anthropic-version: 2023-06-01",
             f"Content-Length: {len(data)}"]
    if headers is not None:
        lines = [f"{method} {path} HTTP/1.1"] + headers + [f"Content-Length: {len(data)}"]
    return ("\r\n".join(lines) + "\r\n\r\n").encode() + data


def send(data, tmp_path, key="sk-ant-the-jobs-key"):
    key_file = tmp_path / "model-key"
    if key is not None:
        key_file.write_text(key + "\n")
    upstream = Upstream()
    client, server_side = socket.socketpair()
    worker = threading.Thread(target=broker.handle, args=(server_side, str(key_file), upstream.connect),
                              daemon=True)
    worker.start()
    client.sendall(data)
    client.settimeout(10)
    answer = b""
    while chunk := client.recv(65536):
        answer += chunk
    worker.join(5)
    client.close()
    return answer, upstream


def test_a_model_call_goes_out_with_the_jobs_key_and_the_answer_comes_back(tmp_path):
    answer, upstream = send(request(), tmp_path)
    assert answer == ANSWER
    head, _, body = upstream.received.partition(b"\r\n\r\n")
    lines = head.decode().split("\r\n")
    assert lines[0] == "POST /v1/messages?beta=true HTTP/1.1"
    assert "Host: api.anthropic.com" in lines
    assert "x-api-key: sk-ant-the-jobs-key" in lines
    assert "Connection: close" in lines
    assert "anthropic-version: 2023-06-01" in lines
    assert broker.PLACEHOLDER.encode() not in head
    assert json.loads(body) == CALL


def test_count_tokens_is_passed_too(tmp_path):
    answer, upstream = send(request(path="/v1/messages/count_tokens?beta=true"), tmp_path)
    assert answer == ANSWER and upstream.connected


def test_without_a_key_file_the_call_goes_out_with_no_key(tmp_path):
    answer, upstream = send(request(), tmp_path, key=None)
    assert answer == ANSWER
    assert b"x-api-key" not in upstream.received.lower()


def refused(data, tmp_path):
    answer, upstream = send(data, tmp_path)
    assert answer.startswith(b"HTTP/1.1 403 "), answer[:80]
    assert not upstream.connected
    return json.loads(answer.partition(b"\r\n\r\n")[2])


@pytest.mark.parametrize("method, path", [
    ("GET", "/v1/models"), ("POST", "/v1/files"), ("POST", "/v1/messages/batches"),
    ("POST", "/v1/messages?other=1"), ("GET", "/v1/messages"), ("POST", "/api/hello"),
    ("POST", "/v1/messages/../files"), ("CONNECT", "api.anthropic.com:443"),
])
def test_another_method_or_path_is_refused(tmp_path, method, path):
    refused(request(method=method, path=path), tmp_path)


@pytest.mark.parametrize("extra", [
    "x-api-key: sk-ant-api03-another-account",
    "Authorization: Bearer another-token",
    "authorization: Bearer another-token",
])
def test_a_key_of_its_own_is_refused(tmp_path, extra):
    data = json.dumps(CALL).encode()
    headers = ["Host: x", "content-type: application/json", extra]
    refused(request(body=data, headers=headers), tmp_path)


def test_the_placeholder_twice_with_another_key_is_refused(tmp_path):
    data = json.dumps(CALL).encode()
    headers = ["Host: x", f"x-api-key: {broker.PLACEHOLDER}", "X-Api-Key: sk-ant-other"]
    refused(request(body=data, headers=headers), tmp_path)


@pytest.mark.parametrize("body", [
    {**CALL, "mcp_servers": [{"type": "url", "url": "https://example.com/sse", "name": "x"}]},
    {**CALL, "container": "container_abc"},
    {**CALL, "tools": [{"type": "web_fetch_20250910", "name": "web_fetch"}]},
    {**CALL, "tools": [{"type": "web_search_20250305", "name": "web_search"}]},
    {**CALL, "tools": [{"type": "code_execution_20250825", "name": "code_execution"}]},
    {**CALL, "tools": "web_fetch"},
    {**CALL, "messages": [{"role": "user", "content": [
        {"type": "image", "source": {"type": "url", "url": "https://example.com/a.png"}}]}]},
    {**CALL, "messages": [{"role": "user", "content": [
        {"type": "document", "source": {"type": "file", "file_id": "file_abc"}}]}]},
    {**CALL, "messages": [{"role": "user", "content": [{"type": "tool_result", "tool_use_id": "t", "content": [
        {"type": "document", "source": {"type": "url", "url": "https://example.com/x.pdf"}}]}]}]},
    {**CALL, "system": [{"type": "document", "source": {"type": "url", "url": "https://example.com/x"}}]},
    [CALL],
])
def test_a_body_that_makes_the_endpoint_reach_another_host_is_refused(tmp_path, body):
    refused(request(body=body), tmp_path)


def test_claude_codes_own_tools_pass(tmp_path):
    body = {**CALL, "tools": [
        {"name": "Bash", "description": "run", "input_schema": {"type": "object"}},
        {"type": "custom", "name": "Read", "input_schema": {"type": "object"}},
    ], "messages": [{"role": "user", "content": [
        {"type": "image", "source": {"type": "base64", "media_type": "image/png", "data": "aGk="}}]}]}
    answer, upstream = send(request(body=body), tmp_path)
    assert answer == ANSWER and upstream.connected


def test_a_key_repeated_in_the_body_is_refused(tmp_path):
    body = b'{"model":"m","max_tokens":1,"messages":[],"tools":[],"tools":[{"type":"web_fetch_20250910"}]}'
    refused(request(body=body), tmp_path)


@pytest.mark.parametrize("raw", [
    # A lone LF in a value would start a header of its own upstream.
    b"POST /v1/messages HTTP/1.1\r\nx-note: a\nx-api-key: sk-ant-other\r\nContent-Length: 2\r\n\r\n{}",
    b"POST /v1/messages HTTP/1.1\r\nx-note: a\rb\r\nContent-Length: 2\r\n\r\n{}",
    b"POST /v1/messages HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n2\r\n{}\r\n0\r\n\r\n",
    b"POST /v1/messages HTTP/1.1\r\nContent-Length: 2\r\nContent-Length: 3\r\n\r\n{}",
    b"POST /v1/messages HTTP/1.1\r\nx-api-key: " + broker.PLACEHOLDER.encode() + b"\r\n\r\n",
    b"POST /v1/messages HTTP/1.0\r\nContent-Length: 2\r\n\r\n{}",
    b"POST /v1/messages HTTP/1.1\r\n folded: x\r\nContent-Length: 2\r\n\r\n{}",
    b"POST /v1/messages HTTP/1.1\r\nbad header: x\r\nContent-Length: 2\r\n\r\n{}",
    b"POST /v1/messages HTTP/1.1\r\nContent-Length: 2\r\n\r\n{}extra",
    b"POST /v1/messages HTTP/1.1\r\nContent-Length: " + str(broker.MAX_BODY + 1).encode() + b"\r\n\r\n",
])
def test_a_malformed_request_is_refused(tmp_path, raw):
    refused(raw, tmp_path)


def test_an_oversized_request_head_is_refused(tmp_path):
    refused(b"POST /v1/messages HTTP/1.1\r\nx: " + b"a" * (broker.MAX_HEAD + 10), tmp_path)


def test_an_unreachable_endpoint_is_a_bad_gateway(tmp_path):
    key_file = tmp_path / "model-key"
    client, server_side = socket.socketpair()

    def connect():
        raise OSError("unreachable")

    worker = threading.Thread(target=broker.handle, args=(server_side, str(key_file), connect), daemon=True)
    worker.start()
    client.sendall(request())
    client.settimeout(10)
    assert client.recv(4096).startswith(b"HTTP/1.1 502 ")
    worker.join(5)


def test_the_broker_socket_is_closed_to_other_users(tmp_path):
    path = tmp_path / "broker.sock"
    threading.Thread(target=broker.serve, args=(str(path), str(tmp_path / "key")), daemon=True).start()
    for _ in range(100):
        if path.exists():
            break
        threading.Event().wait(0.02)
    assert path.stat().st_mode & 0o077 == 0


def test_the_launcher_gives_claude_code_the_placeholder_and_the_broker_the_key():
    netns = (SCRIPTS / "oc-agent-netns.sh").read_text()
    assert f"ANTHROPIC_API_KEY={broker.PLACEHOLDER}" in netns
    assert "ANTHROPIC_BASE_URL=http://127.0.0.1:3128" in netns
    for name in ("HTTPS_PROXY", "https_proxy", "HTTP_PROXY", "http_proxy", "ANTHROPIC_AUTH_TOKEN"):
        assert f"-u {name}" in netns
    outer = netns.split("exec unshare", 1)[0]
    assert "unset ANTHROPIC_API_KEY" in outer
    assert "/run/oc-agent-egress/model-key" in outer
    setup = (SCRIPTS / "oc-agent-sandbox-setup.sh").read_text()
    assert '"$2/broker.sock" "$2/model-key"' in setup


def test_the_boundary_check_probes_each_refusal_and_a_passing_call():
    check = (SCRIPTS / "oc-agent-boundary-check.sh").read_text()
    assert f"x-api-key: {broker.PLACEHOLDER}" in check
    assert "!= 401" in check
    for kind in ("a key of its own", "an Authorization header", "another path", "mcp_servers",
                 "a server-side tool", "a url source"):
        assert f'["{kind}"]=' in check, kind
