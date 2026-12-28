"""Tests for the egress proxy and bridge that limit Claude Code's network.

The proxy's request handling is driven over a socket pair, with the upstream
connection replaced by a local echo server, so no test leaves the machine.
"""

import importlib.util
import os
import re
import socket
import ssl
import struct
import subprocess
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


def real_client_hello(server_name):
    """The ClientHello records this machine's OpenSSL sends for server_name."""
    incoming, outgoing = ssl.MemoryBIO(), ssl.MemoryBIO()
    context = ssl.create_default_context()
    context.check_hostname = server_name is not None
    tls = context.wrap_bio(incoming, outgoing, server_hostname=server_name)
    with pytest.raises(ssl.SSLWantReadError):
        tls.do_handshake()
    return outgoing.read()


def ext(kind, data):
    return struct.pack("!HH", kind, len(data)) + data


def sni(*names):
    entries = b"".join(b"\x00" + struct.pack("!H", len(n)) + n for n in names)
    return ext(0, struct.pack("!H", len(entries)) + entries)


def hello_body(*extensions):
    exts = b"".join(extensions)
    return (b"\x03\x03" + b"r" * 32 + b"\x00" + b"\x00\x02\x13\x01" + b"\x01\x00"
            + struct.pack("!H", len(exts)) + exts)


def records(body, sizes=None, trailer=b""):
    """body as a ClientHello handshake message, then trailer, in TLS records of the given sizes."""
    handshake = b"\x01" + len(body).to_bytes(3, "big") + body + trailer
    sizes = sizes or [len(handshake)]
    out, pos = b"", 0
    for size in sizes:
        chunk = handshake[pos:pos + size]
        out += b"\x16\x03\x01" + struct.pack("!H", len(chunk)) + chunk
        pos += size
    assert pos >= len(handshake)
    return out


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


def tunnel(first_bytes, chunk=None):
    """Open a tunnel to the model endpoint and send first_bytes into it.

    Returns the client socket, the worker, and the far end of the upstream
    connection, so a test sees exactly what the proxy passed on.
    """
    upstream, far = socket.socketpair()
    far.settimeout(5)

    def connect(target, timeout):
        assert target == ("api.anthropic.com", 443)
        return upstream

    client, worker = run_handle(b"CONNECT api.anthropic.com:443 HTTP/1.1\r\n\r\n", connect)
    assert recv_head(client).startswith(b"HTTP/1.1 200")
    step = chunk or len(first_bytes) or 1
    for i in range(0, len(first_bytes), step):
        client.sendall(first_bytes[i:i + step])
    return client, worker, far


def test_a_tunnel_carries_bytes_both_ways():
    hello = real_client_hello("api.anthropic.com")
    client, worker, far = tunnel(hello)
    got = b""
    while len(got) < len(hello):
        got += far.recv(65536)
    assert got == hello
    far.sendall(b"server hello")
    client.settimeout(5)
    assert client.recv(4096) == b"server hello"
    client.sendall(b"more")
    assert far.recv(4096) == b"more"
    client.close()
    worker.join(5)


def test_a_client_hello_split_over_records_and_packets_is_read_whole():
    hello = records(hello_body(sni(b"API.anthropic.com")), sizes=[7, 30, 500])
    client, worker, far = tunnel(hello, chunk=3)
    got = b""
    while len(got) < len(hello):
        got += far.recv(65536)
    assert got == hello
    client.close()
    worker.join(5)


@pytest.mark.parametrize("first_bytes", [
    pytest.param(lambda: real_client_hello("github.com"), id="another server name"),
    pytest.param(lambda: real_client_hello(None), id="no server name"),
    pytest.param(lambda: records(hello_body(sni(b"api.anthropic.com"), ext(0xFE0D, b"x" * 40))), id="ECH"),
    pytest.param(lambda: records(hello_body(sni(b"api.anthropic.com"), sni(b"github.com"))), id="two SNI fields"),
    pytest.param(lambda: records(hello_body(sni(b"api.anthropic.com", b"github.com"))), id="two names"),
    pytest.param(lambda: records(hello_body(sni(b"api.anthropic.com.evil.example"))), id="longer name"),
    pytest.param(lambda: records(hello_body(sni(b"api.anthropic.com")))[:-1], id="cut short"),
    pytest.param(lambda: records(hello_body(sni(b"api.anthropic.com")), trailer=b"\x01\x00\x00\x00"), id="more in its records"),
    pytest.param(lambda: b"GET / HTTP/1.1\r\nHost: github.com\r\n\r\n", id="not TLS"),
])
def test_a_tunnel_without_the_model_endpoint_server_name_passes_nothing_on(first_bytes, capsys):
    client, worker, far = tunnel(first_bytes())
    client.shutdown(socket.SHUT_WR)
    worker.join(5)
    assert not worker.is_alive()
    assert far.recv(65536) == b""
    assert "refused TLS server name" in capsys.readouterr().err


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


def test_the_boundary_check_probes_another_and_a_missing_server_name():
    check = (SCRIPTS / "oc-agent-boundary-check.sh").read_text().replace("\\\n", " ")
    assert re.search(r"in_claude_ns curl [^\n]*--connect-to github\.com:443:api\.anthropic\.com:443", check)
    assert re.search(r"in_claude_ns bash -c 'timeout \d+ openssl s_client [^']*-noservername", check)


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


def test_the_docker_probe_does_not_mistake_the_hiding_dev_null_for_the_socket():
    check = (SCRIPTS / "oc-agent-boundary-check.sh").read_text()
    probes = re.findall(r"as_agent test [^;\n]*docker\.sock[^;\n]*", check)
    assert probes and all(" -S " in p for p in probes)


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


dns_probe = load("oc_agent_dns_probe", "oc-agent-dns-probe.py")


def dns_server(answer):
    server = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    server.bind(("127.0.0.1", 0))

    def serve():
        data, peer = server.recvfrom(4096)
        server.sendto(answer(data), peer)

    threading.Thread(target=serve, daemon=True).start()
    return server


def reply(query, rcode=0, addresses=()):
    flags = 0x8180 | rcode
    head = query[:2] + flags.to_bytes(2, "big") + b"\x00\x01" + len(addresses).to_bytes(2, "big")
    records = b"".join(
        b"\xc0\x0c\x00\x01\x00\x01\x00\x00\x00\x3c\x00\x04" + socket.inet_aton(a) for a in addresses
    )
    return head + b"\x00\x00\x00\x00" + query[12:] + records


def probe(monkeypatch, capsys, server, name):
    monkeypatch.setattr(dns_probe, "PORT", server.getsockname()[1])
    monkeypatch.setattr("sys.argv", ["oc-agent-dns-probe.py", "127.0.0.1", name])
    rc = dns_probe.main()
    return rc, capsys.readouterr().out.split()


def test_the_dns_probe_prints_the_addresses_it_got(monkeypatch, capsys):
    server = dns_server(lambda q: reply(q, addresses=("172.18.0.3", "172.18.0.4")))
    assert probe(monkeypatch, capsys, server, "elasticsearch") == (0, ["172.18.0.3", "172.18.0.4"])


@pytest.mark.parametrize("answer", [lambda q: reply(q, rcode=2), lambda q: reply(q, rcode=3), lambda q: reply(q)])
def test_the_dns_probe_fails_without_an_address(monkeypatch, capsys, answer):
    assert probe(monkeypatch, capsys, dns_server(answer), "github.com")[0] == 1


def test_the_dns_probe_ignores_an_answer_to_another_query(monkeypatch, capsys):
    server = dns_server(lambda q: reply(bytes([q[0] ^ 0xFF]) + q[1:], addresses=("1.2.3.4",)))
    assert probe(monkeypatch, capsys, server, "github.com")[0] == 1


def test_the_container_rules_the_setup_adds_are_the_ones_checked():
    setup = (SCRIPTS / "oc-agent-sandbox-setup.sh").read_text()
    check = (SCRIPTS / "oc-agent-container-egress-check.sh").read_text()
    sink = re.search(r"^dns_sink=(\S+)$", setup, re.M).group(1)
    assert f'["{sink}"]' in check and f"-d {sink} -j REJECT" in check
    for text in (setup, check):
        assert "for bridge in docker0 'br-+'; do" in text
        assert '-C DOCKER-USER -i "$bridge" -j OC_CONTAINER_OUT' in text
    # The check compares the whole chain with what the setup builds.
    built = re.findall(r'sudo "\$ipt" -A OC_CONTAINER_OUT (.*)$', setup, re.M)
    assert built == ["-o docker0 -j RETURN", "-o br-+ -j RETURN", "-j REJECT"]
    expected = re.search(r'expected="-N OC_CONTAINER_OUT\n(.*?)"\n', check, re.S).group(1).splitlines()
    assert [line.removeprefix("-A OC_CONTAINER_OUT ") for line in expected] == [
        *built[:-1], "-j REJECT --reject-with ${reject}"]


def test_the_container_check_runs_wherever_the_agents_code_meets_a_stack():
    for script in ("oc-agent-boundary-check.sh", "nightly-fix-verify.sh"):
        assert "oc-agent-container-egress-check.sh" in (SCRIPTS / script).read_text()


def test_the_unskip_verify_stack_is_checked_before_the_baseline_runs():
    workflow = (SCRIPTS.parent / "workflows" / "c8-orchestration-cluster-unskip-verify-agent.yml").read_text()
    start = workflow.index("- name: Start verify environment")
    check = workflow.index("oc-agent-container-egress-check.sh", start)
    assert check < workflow.index("- name: Baseline run", start)
    assert "if:" not in workflow[start:check].split("run: |", 1)[1]


def test_a_leaking_nightly_verify_stack_stops_publish():
    workflow = (SCRIPTS.parent / "workflows" / "c8-orchestration-cluster-e2e-nightly-fix.yml").read_text()
    verify = (SCRIPTS / "nightly-fix-verify.sh").read_text()
    assert re.search(r"oc-agent-container-egress-check\.sh\"; then\n(?:.*\n){0,4}\s+exit 3\n", verify)
    assert verify.count("exit 3") == 1
    assert '"$rc" -eq 3' in workflow and "container_egress=open" in workflow
    publish = workflow[workflow.index("\n  publish:") :].split("\n    runs-on:", 1)[0]
    assert "needs.verify.outputs.container_egress != 'open'" in publish


def test_the_flakiness_shard_runs_the_refs_tests_only_in_a_checked_sandbox():
    workflow = (SCRIPTS.parent / "workflows" / "c8-orchestration-cluster-flakiness-shard-run.yml").read_text()

    def at(text):
        return workflow.index(text)

    # The setup restarts Docker, so it comes before any container starts.
    assert at("- name: Set up the test sandbox") < at("- name: Log in to Docker Hub") < at("- name: Start the stack")
    # Checked with the stack up, so its containers are covered too.
    assert at("- name: Wait for the stack") < at("oc-agent-boundary-check.sh") < at("- name: Run the nightly test selection")
    run = workflow[at("- name: Run the nightly test selection"):at("- name: Collect the shard's report")]
    assert "npx playwright" not in run
    assert run.count("/usr/libexec/oc-agent/oc-agent-playwright ") == 2
    # Steps and composite actions come from the workflow's commit, not the ref under test.
    tooling = workflow[at("- name: Checkout the workflow's commit for tooling"):at("- name: Checkout test code")]
    assert "ref: ${{ github.sha }}" in tooling
    assert "path:" not in tooling
    assert "path: ref\n" in workflow[at("- name: Checkout test code"):]


@pytest.mark.parametrize("inspect, message", [
    ("exit 1", "cannot inspect container abc"),
    ("echo '/db|0|bridge'", "db has no running process to probe"),
])
def test_the_container_check_fails_for_a_container_it_cannot_probe(tmp_path, inspect, message):
    bin_dir = tmp_path / "bin"
    bin_dir.mkdir()
    # Stand-ins: every rule and Docker's resolver setting are in place, one container runs.
    (bin_dir / "sudo").write_text("""#!/bin/bash
[ "$1" = -n ] && shift
case "$1" in
  iptables|ip6tables)
    if [ "$2" = -S ]; then
      reject=icmp-port-unreachable; [ "$1" = ip6tables ] && reject=icmp6-port-unreachable
      printf '%s\\n' "-N OC_CONTAINER_OUT" "-A OC_CONTAINER_OUT -o docker0 -j RETURN" \\
        "-A OC_CONTAINER_OUT -o br-+ -j RETURN" "-A OC_CONTAINER_OUT -j REJECT --reject-with $reject"
    fi ;;
  jq) echo '["192.0.2.53"]' ;;
  *) exit 1 ;;
esac
""")
    (bin_dir / "docker").write_text(f"""#!/bin/bash
case "$1" in
  ps) echo abc ;;
  inspect) {inspect} ;;
esac
""")
    for stub in bin_dir.iterdir():
        stub.chmod(0o755)
    result = subprocess.run(["bash", str(SCRIPTS / "oc-agent-container-egress-check.sh")],
                            env={**os.environ, "PATH": f"{bin_dir}:{os.environ['PATH']}"},
                            capture_output=True, text=True, timeout=60)
    assert result.returncode == 1
    assert message in result.stdout
    assert "Docker's resolver" not in result.stdout and "OC_CONTAINER_OUT" not in result.stdout
