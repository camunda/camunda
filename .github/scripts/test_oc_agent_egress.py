"""Tests for the bridge, namespace and sandbox checks that limit the agents' network.

The model broker has its own tests (test_oc_agent_model_broker.py).
"""

import importlib.util
import os
import re
import socket
import subprocess
import threading
from pathlib import Path

import pytest

SCRIPTS = Path(__file__).resolve().parent


def load(name, file):
    spec = importlib.util.spec_from_file_location(name, SCRIPTS / file)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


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


def test_the_bridge_forwards_to_the_broker_socket(tmp_path):
    path = str(tmp_path / "broker.sock")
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


def test_the_namespace_shell_sets_the_broker_socket_only_once():
    inner = (SCRIPTS / "oc-agent-netns.sh").read_text().split("unshare --net", 1)[1]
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
