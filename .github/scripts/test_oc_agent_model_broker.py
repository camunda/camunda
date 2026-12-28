"""Tests for oc-agent-model-broker.py, the only way out of Claude Code's namespace.

Each request goes over a socket pair, with the TLS connection to the model
endpoint replaced by a local server that records what it got, so no test
leaves the machine.
"""

import importlib.util
import json
import os
import re
import shutil
import socket
import ssl
import subprocess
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
    outer = netns.split("unshare --net", 1)[0]
    assert "unset ANTHROPIC_API_KEY" in outer
    assert "/run/oc-agent-egress/model-key" in outer
    setup = (SCRIPTS / "oc-agent-sandbox-setup.sh").read_text()
    assert '"$2/broker.sock" "$2/model-key"' in setup


def test_the_boundary_check_probes_each_refusal_and_a_passing_call():
    check = (SCRIPTS / "oc-agent-boundary-check.sh").read_text()
    assert f"x-api-key: {broker.PLACEHOLDER}" in check
    assert "!= 401" in check
    # The placeholder check passes a key through sudo, as the workflows do.
    assert re.search(r"ANTHROPIC_API_KEY=\S+ \\\n\s*sudo -n --preserve-env=ANTHROPIC_API_KEY \"\$bin/oc-agent-netns\" -- "
                     r"printenv ANTHROPIC_API_KEY", check)
    for kind in ("a key of its own", "an Authorization header", "another path", "mcp_servers",
                 "a server-side tool", "a url source"):
        assert f'["{kind}"]=' in check, kind


def test_the_answer_stops_when_the_client_goes_away(tmp_path):
    key_file = tmp_path / "model-key"
    client, server_side = socket.socketpair()
    ours, theirs = socket.socketpair()
    worker = threading.Thread(target=broker.handle, args=(server_side, str(key_file), lambda: ours),
                              daemon=True)
    worker.start()
    client.sendall(request())
    theirs.settimeout(5)
    assert theirs.recv(65536).startswith(b"POST /v1/messages")
    theirs.sendall(b"HTTP/1.1 200 OK\r\n\r\nevent: ping\n\n")
    client.settimeout(5)
    assert client.recv(65536).startswith(b"HTTP/1.1 200 OK")
    client.close()
    worker.join(5)
    assert not worker.is_alive()
    # The endpoint sees its connection closed although it never ended the answer.
    assert theirs.recv(65536) == b""


def test_the_broker_runs_a_bounded_number_of_handlers(tmp_path, monkeypatch):
    monkeypatch.setattr(broker, "MAX_HANDLERS", 1)
    path = tmp_path / "broker.sock"
    release = threading.Event()
    calls = []

    def connect():
        calls.append(1)
        release.wait(10)
        raise OSError("unreachable")

    threading.Thread(target=broker.serve, args=(str(path), str(tmp_path / "key"), connect),
                     daemon=True).start()
    for _ in range(100):
        if path.exists():
            break
        threading.Event().wait(0.02)
    clients = []
    for _ in range(2):
        client = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        client.connect(str(path))
        client.settimeout(10)
        client.sendall(request())
        clients.append(client)
    threading.Event().wait(0.5)
    assert len(calls) == 1
    release.set()
    for client in clients:
        assert client.recv(4096).startswith(b"HTTP/1.1 502 ")
        client.close()
    assert len(calls) == 2


def test_the_launcher_removes_the_key_however_the_run_ends():
    netns = (SCRIPTS / "oc-agent-netns.sh").read_text()
    outer = netns.split("unshare --net", 1)[0]
    assert "exec unshare" not in netns
    trap = """trap 'rm -f "$key_file" "${key_file}.tmp"' EXIT"""
    # Set before the key is written; a launch without a key removes an old one.
    assert outer.index(trap) < outer.index('printf \'%s\\n\' "$ANTHROPIC_API_KEY"')
    assert outer.index('\nrm -f "$key_file" "${key_file}.tmp"\n') < outer.index('if [ -n "${ANTHROPIC_API_KEY:-}" ]')
    after = netns.rsplit("oc-agent-netns \"$sock\" \"$@\" &", 1)[1]
    assert """trap 'kill -TERM "$ns" 2>/dev/null' TERM INT HUP""" in after
    assert 'exit "$rc"' in after


def test_a_partial_tls_record_does_not_keep_a_gone_clients_call_open(tmp_path):
    if shutil.which("openssl") is None:
        pytest.skip("needs openssl")
    cert, key = tmp_path / "cert.pem", tmp_path / "key.pem"
    subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-subj", "/CN=localhost",
                    "-days", "1", "-keyout", str(key), "-out", str(cert)], check=True, capture_output=True)
    server_ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    server_ctx.load_cert_chain(cert, key)
    client_ctx = ssl.create_default_context(cafile=str(cert))
    client_ctx.check_hostname = False
    sent_partial = threading.Event()
    endpoint_done = threading.Event()

    def connect():
        ours, theirs = socket.socketpair()

        def serve():
            with server_ctx.wrap_socket(theirs, server_side=True) as tls:
                tls.settimeout(5)
                received = b""
                while b"\r\n\r\n" not in received:
                    received += tls.recv(65536)
                tls.sendall(b"HTTP/1.1 200 OK\r\n\r\nevent: ping\n\n")
                # The first bytes of the next record only, sent below TLS.
                raw = socket.socket(fileno=os.dup(tls.fileno()))
                raw.sendall(b"\x17\x03\x03")
                raw.detach()
                sent_partial.set()
                try:
                    tls.recv(65536)
                except OSError:
                    pass
                endpoint_done.set()

        threading.Thread(target=serve, daemon=True).start()
        return client_ctx.wrap_socket(ours, server_hostname="localhost")

    client, server_side = socket.socketpair()
    worker = threading.Thread(target=broker.handle, args=(server_side, str(tmp_path / "model-key"), connect),
                              daemon=True)
    worker.start()
    client.sendall(request())
    client.settimeout(10)
    assert client.recv(65536).startswith(b"HTTP/1.1 200 OK")
    assert sent_partial.wait(5)
    client.close()
    worker.join(5)
    assert not worker.is_alive()
    assert endpoint_done.wait(5)


def test_a_gone_client_ends_the_call_while_its_request_is_still_being_sent(tmp_path):
    ours, theirs = socket.socketpair()
    # An endpoint that never reads, so a large request cannot all be sent.
    big = {**CALL, "messages": [{"role": "user", "content": "x" * (4 * 1024 * 1024)}]}
    client, server_side = socket.socketpair()
    worker = threading.Thread(target=broker.handle, args=(server_side, str(tmp_path / "model-key"), lambda: ours),
                              daemon=True)
    worker.start()
    sender = threading.Thread(target=client.sendall, args=(request(big),), daemon=True)
    sender.start()
    sender.join(10)
    theirs.settimeout(5)
    assert theirs.recv(4096).startswith(b"POST /v1/messages")
    client.close()
    worker.join(5)
    assert not worker.is_alive()
    theirs.close()


def test_a_read_that_tls_needs_to_write_for_waits_to_write():
    class Upstream:
        """Raises SSLWantWriteError on its first read, then ends the answer."""

        def __init__(self, sock):
            self.sock, self.reads = sock, 0

        def fileno(self):
            return self.sock.fileno()

        def setblocking(self, flag):
            self.sock.setblocking(flag)

        def send(self, data):
            return len(data)

        def recv(self, size):
            self.reads += 1
            if self.reads == 1:
                raise ssl.SSLWantWriteError()
            return b"" if self.reads > 2 else b"HTTP/1.1 200 OK\r\n\r\n"

    ours, theirs = socket.socketpair()
    client, conn = socket.socketpair()
    upstream = Upstream(ours)
    # Nothing ever becomes readable on the upstream socket, only writable.
    done = threading.Thread(target=broker.exchange, args=(upstream, conn, b"request"), daemon=True)
    done.start()
    done.join(5)
    assert not done.is_alive()
    client.settimeout(5)
    assert client.recv(4096) == b"HTTP/1.1 200 OK\r\n\r\n"


def test_a_url_source_outside_system_and_messages_is_refused(tmp_path):
    body = {**CALL, "context_management": {"documents": [{"source": {"type": "url", "url": "https://example.com"}}]}}
    answer, upstream = send(request(body=body), tmp_path)
    assert answer.startswith(b"HTTP/1.1 403 ") and not upstream.connected


def test_a_tool_schema_with_a_property_named_source_passes(tmp_path):
    schema = {"type": "object", "properties": {"source": {"type": "file"}}}
    body = {**CALL, "tools": [{"name": "Upload", "description": "up", "input_schema": schema}]}
    answer, upstream = send(request(body=body), tmp_path)
    assert answer == ANSWER and upstream.connected


def test_the_launcher_runs_one_launch_at_a_time():
    netns = (SCRIPTS / "oc-agent-netns.sh").read_text()
    outer = netns.split("unshare --net", 1)[0]
    lock = "flock -n 9 ||"
    # Taken before the key file is touched; the namespace does not inherit the lock.
    assert outer.index(lock) < outer.index("trap 'rm -f \"$key_file\"")
    assert "unshare --net --mount --propagation private 9>&- --" in netns


def test_an_early_answer_is_relayed_while_the_request_is_still_being_sent(tmp_path):
    ours, theirs = socket.socketpair()
    big = {**CALL, "messages": [{"role": "user", "content": "x" * (4 * 1024 * 1024)}]}
    client, server_side = socket.socketpair()
    worker = threading.Thread(target=broker.handle, args=(server_side, str(tmp_path / "model-key"), lambda: ours),
                              daemon=True)
    worker.start()
    threading.Thread(target=client.sendall, args=(request(big),), daemon=True).start()
    theirs.settimeout(5)
    assert theirs.recv(4096).startswith(b"POST /v1/messages")
    # The endpoint answers and stops reading, as it does for 413 or 429.
    theirs.sendall(b"HTTP/1.1 413 Payload Too Large\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
    client.settimeout(5)
    assert client.recv(4096).startswith(b"HTTP/1.1 413")
    theirs.close()
    worker.join(5)
    assert not worker.is_alive()


def test_a_client_gone_before_the_upstream_connects_sends_nothing(tmp_path):
    ours, theirs = socket.socketpair()
    client, server_side = socket.socketpair()
    closed = threading.Event()

    def connect():
        assert closed.wait(5)
        return ours

    worker = threading.Thread(target=broker.handle, args=(server_side, str(tmp_path / "model-key"), connect),
                              daemon=True)
    worker.start()
    client.sendall(request())
    client.close()
    closed.set()
    worker.join(5)
    assert not worker.is_alive()
    theirs.settimeout(5)
    assert theirs.recv(65536) == b""


def test_a_client_gone_between_writes_stops_the_request():
    client, conn = socket.socketpair()

    class Upstream:
        """Takes 10 bytes a write; the client leaves after the first."""

        def __init__(self, sock):
            self.sock, self.sent = sock, b""

        def fileno(self):
            return self.sock.fileno()

        def setblocking(self, flag):
            self.sock.setblocking(flag)

        def send(self, data):
            self.sent += bytes(data[:10])
            client.close()
            return min(len(data), 10)

        def recv(self, size):
            raise BlockingIOError()

    ours, _theirs = socket.socketpair()
    upstream = Upstream(ours)
    done = threading.Thread(target=broker.exchange, args=(upstream, conn, b"x" * 1000), daemon=True)
    done.start()
    done.join(5)
    assert not done.is_alive()
    assert upstream.sent == b"x" * 10
