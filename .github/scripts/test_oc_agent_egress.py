"""Tests for the egress proxy and bridge that limit Claude Code's network.

The proxy's request handling is driven over a socket pair, with the upstream
connection replaced by a local echo server, so no test leaves the machine.
"""

import importlib.util
import re
import socket
import threading
from pathlib import Path

import pytest

SCRIPTS = Path(__file__).resolve().parent
ALLOW = frozenset({"api.anthropic.com"})


def load(name, file):
    spec = importlib.util.spec_from_file_location(name, SCRIPTS / file)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


proxy = load("oc_agent_egress_proxy", "oc-agent-egress-proxy.py")
bridge = load("oc_agent_egress_bridge", "oc-agent-egress-bridge.py")


def echo_server(family=socket.AF_INET, path=None):
    server = socket.socket(family, socket.SOCK_STREAM)
    server.bind(path if path else ("127.0.0.1", 0))
    server.listen(4)

    def serve():
        while True:
            try:
                conn, _ = server.accept()
            except OSError:
                return
            with conn:
                while data := conn.recv(4096):
                    conn.sendall(b"echo:" + data)

    threading.Thread(target=serve, daemon=True).start()
    return server


def recv_head(sock):
    # One byte at a time, so tunnelled bytes sent right after the header stay unread.
    sock.settimeout(10)
    head = b""
    while not head.endswith(b"\r\n\r\n"):
        data = sock.recv(1)
        if not data:
            break
        head += data
    return head


def run_handle(request, connect):
    client, server_side = socket.socketpair()
    worker = threading.Thread(target=proxy.handle, args=(server_side, ALLOW, connect), daemon=True)
    worker.start()
    client.sendall(request)
    return client, worker


@pytest.mark.parametrize("line", [
    "CONNECT api.anthropic.com:443 HTTP/1.1",
    "CONNECT API.Anthropic.com:443 HTTP/1.0",
])
def test_the_model_endpoint_is_tunnelled(line):
    assert proxy.target_of(f"{line}\r\nHost: x\r\n\r\n".encode(), ALLOW) == ("api.anthropic.com", 443)


@pytest.mark.parametrize("line", [
    "CONNECT github.com:443 HTTP/1.1",
    "CONNECT api.anthropic.com:80 HTTP/1.1",
    "CONNECT api.anthropic.com HTTP/1.1",
    "CONNECT api.anthropic.com.evil.example:443 HTTP/1.1",
    "CONNECT 160.79.104.10:443 HTTP/1.1",
    "CONNECT [::1]:443 HTTP/1.1",
    "GET http://api.anthropic.com/ HTTP/1.1",
    "CONNECT api.anthropic.com:443",
    "CONNECT api.anthropic.com:443 SPDY/3",
])
def test_anything_else_is_refused(line):
    assert proxy.target_of(f"{line}\r\n\r\n".encode(), ALLOW) is None


def test_a_tunnel_carries_bytes_both_ways():
    upstream = echo_server()
    port = upstream.getsockname()[1]
    seen = []

    def connect(target, timeout):
        seen.append(target)
        return socket.create_connection(("127.0.0.1", port), timeout=timeout)

    client, worker = run_handle(b"CONNECT api.anthropic.com:443 HTTP/1.1\r\n\r\nearly", connect)
    assert recv_head(client).startswith(b"HTTP/1.1 200")
    assert client.recv(4096) == b"echo:early"
    client.sendall(b"hello")
    assert client.recv(4096) == b"echo:hello"
    client.close()
    worker.join(5)
    upstream.close()
    assert seen == [("api.anthropic.com", 443)]


def test_a_refused_host_is_never_connected_to(capsys):
    def connect(target, timeout):
        raise AssertionError(f"connected to {target}")

    client, worker = run_handle(b"CONNECT github.com:443 HTTP/1.1\r\n\r\n", connect)
    assert recv_head(client).startswith(b"HTTP/1.1 403")
    worker.join(5)
    assert "refused CONNECT github.com:443" in capsys.readouterr().err


def test_an_unreachable_endpoint_is_a_bad_gateway():
    def connect(target, timeout):
        raise OSError("unreachable")

    client, worker = run_handle(b"CONNECT api.anthropic.com:443 HTTP/1.1\r\n\r\n", connect)
    assert recv_head(client).startswith(b"HTTP/1.1 502")
    worker.join(5)


def test_an_oversized_request_head_is_dropped():
    def connect(target, timeout):
        raise AssertionError("connected")

    client, worker = run_handle(b"CONNECT " + b"a" * (proxy.MAX_HEAD + 10), connect)
    worker.join(5)
    assert not worker.is_alive()
    assert client.recv(4096) == b""


def test_the_proxy_socket_is_closed_to_other_users(tmp_path):
    path = str(tmp_path / "proxy.sock")
    threading.Thread(target=proxy.serve, args=(path, ALLOW), daemon=True).start()
    for _ in range(100):
        if Path(path).exists():
            break
        threading.Event().wait(0.02)
    assert Path(path).stat().st_mode & 0o077 == 0


def test_the_bridge_forwards_to_the_proxy_socket(tmp_path):
    path = str(tmp_path / "proxy.sock")
    upstream = echo_server(socket.AF_UNIX, path)
    server = socket.socket()
    server.bind(("127.0.0.1", 0))
    server.listen(1)
    port = server.getsockname()[1]

    def accept_one():
        conn, _ = server.accept()
        bridge.handle(conn, path)

    threading.Thread(target=accept_one, daemon=True).start()
    with socket.create_connection(("127.0.0.1", port), timeout=5) as client:
        client.sendall(b"ping")
        assert client.recv(4096) == b"echo:ping"
    server.close()
    upstream.close()


def test_every_socket_the_namespace_hides_is_probed_by_the_boundary_check():
    netns = (SCRIPTS / "oc-agent-netns.sh").read_text()
    check = (SCRIPTS / "oc-agent-boundary-check.sh").read_text()
    hidden = set(re.search(r"for hidden in ([^;]+); do", netns).group(1).split())
    loops = re.findall(r"for sock in ([^;]+); do", check.replace("\\\n", " "))
    probed = {sock for loop in loops for sock in loop.split()}
    assert {"/run/snapd.socket", "/run/snapd-snap.socket"} <= hidden
    assert hidden <= probed


def test_the_namespace_shell_sets_the_proxy_socket_only_once():
    inner = (SCRIPTS / "oc-agent-netns.sh").read_text().split("exec unshare", 1)[1]
    assert len(re.findall(r"\bsock=", inner)) == 1
    assert not re.search(r"\bfor\s+sock\b", inner)


def test_every_socket_the_test_runs_hide_is_probed_as_the_sandbox_user():
    exec_script = (SCRIPTS / "oc-agent-exec.sh").read_text()
    check = (SCRIPTS / "oc-agent-boundary-check.sh").read_text().replace("\\\n", " ")
    hidden = set(re.search(r"for hidden in ([^;]+); do", exec_script).group(1).split())
    probed = set(re.search(r"for sock in ([^;]+); do\s+if \[ -S \"\$sock\" \] && as_agent", check).group(1).split())
    assert {"/run/snapd.socket", "/run/snapd-snap.socket", "/run/docker.sock"} <= hidden <= probed


def test_the_node_modules_listing_carries_ctime_wherever_it_is_taken():
    # A rename away and back keeps the inode; only the ctime shows it.
    listing = "-printf '%i %y %C@ %p\\n'"
    workflows = SCRIPTS.parent / "workflows"
    files = [SCRIPTS / "oc-agent-sandbox-setup.sh"] + [
        workflows / f"c8-orchestration-cluster-{name}.yml"
        for name in ("e2e-nightly-fix-agent", "unskip-verify-agent", "flakiness-agent", "review-agent")
    ]
    for path in files:
        text = path.read_text()
        assert listing in text, path.name
        assert "-printf '%i %y %p" not in text, path.name


def test_renaming_node_modules_away_and_back_changes_the_listing(tmp_path):
    import os
    import subprocess
    import time

    (tmp_path / "node_modules" / "pkg").mkdir(parents=True)
    listing = ["find", str(tmp_path), "-name", "node_modules", "-prune", "-printf", "%i %y %C@ %p\n"]
    before = subprocess.run(listing, capture_output=True, text=True, check=True).stdout
    time.sleep(0.05)
    os.rename(tmp_path / "node_modules", tmp_path / "deps")
    os.rename(tmp_path / "deps", tmp_path / "node_modules")
    after = subprocess.run(listing, capture_output=True, text=True, check=True).stdout
    assert before.split()[0] == after.split()[0]
    assert before != after
