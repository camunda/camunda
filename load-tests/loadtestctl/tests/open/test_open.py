import base64
import json
import socket
import subprocess
import tempfile
from typing import IO
from unittest import mock

import pytest
from click.testing import CliRunner

from loadtestctl.cli import cli
from loadtestctl.open import credentials
from loadtestctl.open import forward
from loadtestctl.open.apps import APPS
from loadtestctl.open.forward import Forward
from loadtestctl.open.forward import OpenError

FORWARD_KUBECTL = "loadtestctl.open.forward.kubectl"
CREDENTIALS_KUBECTL = "loadtestctl.open.credentials.kubectl"


def completed(stdout: str = "", returncode: int = 0, stderr: str = "") -> subprocess.CompletedProcess[str]:
    return subprocess.CompletedProcess(args=[], returncode=returncode, stdout=stdout, stderr=stderr)


def test_should_use_the_namespace_of_the_current_context() -> None:
    # given
    with mock.patch(FORWARD_KUBECTL, return_value=completed("c8-test\n")) as kubectl:
        # when
        namespace = forward.current_namespace()

    # then
    assert namespace == "c8-test"
    assert kubectl.call_args.args[:3] == ("config", "view", "--minify")


def test_should_fall_back_to_the_default_namespace_when_the_context_sets_none() -> None:
    # given
    with mock.patch(FORWARD_KUBECTL, return_value=completed("")):
        # when
        namespace = forward.current_namespace()

    # then
    assert namespace == "default"


def test_should_always_forward_keycloak_with_the_app() -> None:
    # when
    forwards = forward.forwards_for(APPS["optimize"])

    # then
    assert forwards == [Forward("optimize", 80, 8083), Forward("keycloak", 18080, 18080)]


def test_should_fail_when_the_local_port_is_taken() -> None:
    # given
    with socket.socket() as server:
        server.bind(("127.0.0.1", 0))
        server.listen()
        port = server.getsockname()[1]

        # when / then
        with pytest.raises(OpenError, match=f"port {port} is already in use"):
            forward.ensure_port_free(port)


def test_should_terminate_started_forwards_and_report_the_error_when_one_fails() -> None:
    # given
    healthy = mock.Mock(poll=mock.Mock(return_value=None), wait=mock.Mock(return_value=0))
    broken = mock.Mock(poll=mock.Mock(return_value=1), wait=mock.Mock(return_value=1))

    def popen(command: list[str], stderr: IO[bytes], **_: object) -> mock.Mock:
        process = healthy if "svc/optimize" in command else broken
        if process is broken:
            stderr.write(b"boom")
        return process

    with (
        mock.patch.object(forward, "ensure_port_free"),
        mock.patch("loadtestctl.open.forward.subprocess.Popen", side_effect=popen),
        mock.patch("loadtestctl.open.forward.time.sleep"),
        # when
        pytest.raises(OpenError, match="svc/keycloak failed: boom"),
    ):
        forward.start("c8-test", forward.forwards_for(APPS["optimize"]))

    # then
    healthy.terminate.assert_called_once()


def alive_forward(service: str, port: int) -> forward.Running:
    process = mock.Mock(poll=mock.Mock(return_value=None))
    return forward.Running(Forward(service, 80, port), process, tempfile.TemporaryFile())


def test_should_wait_until_every_forward_listens() -> None:
    # given
    running = [alive_forward("optimize", 8083), alive_forward("keycloak", 18080)]
    listening = {8083: [False, True], 18080: [True]}

    with (
        mock.patch.object(forward, "is_listening", side_effect=lambda port: listening[port].pop(0)),
        mock.patch("loadtestctl.open.forward.time.sleep") as sleep,
    ):
        # when
        forward.wait_ready(running, timeout_seconds=30)

    # then
    assert sleep.call_count == 1


def test_should_fail_when_a_forward_is_not_ready_in_time() -> None:
    # given
    running = [alive_forward("optimize", 8083)]

    with (
        mock.patch.object(forward, "is_listening", return_value=False),
        mock.patch("loadtestctl.open.forward.time.sleep"),
        # when
        pytest.raises(OpenError, match="svc/optimize was not ready after 0 seconds"),
    ):
        forward.wait_ready(running, timeout_seconds=0)


def test_should_treat_an_ipv6_listener_as_a_taken_port() -> None:
    # given
    with (
        mock.patch.object(forward, "is_listening", side_effect=lambda port, host="127.0.0.1": host == "::1"),
        # when
        pytest.raises(OpenError, match="port 8083 is already in use"),
    ):
        forward.ensure_port_free(8083)


def test_should_report_kubectl_output_when_a_forward_is_not_ready_in_time() -> None:
    # given
    item = alive_forward("optimize", 8083)
    item.log.write(b"Unable to connect to the server")

    with (
        mock.patch.object(forward, "is_listening", return_value=False),
        mock.patch("loadtestctl.open.forward.time.sleep"),
        # when
        pytest.raises(OpenError, match="Unable to connect to the server"),
    ):
        forward.wait_ready([item], timeout_seconds=0)


def test_should_report_which_forward_exited_while_waiting() -> None:
    # given
    log = tempfile.TemporaryFile()  # noqa: SIM115
    log.write(b"connection lost")
    dead = forward.Running(Forward("optimize", 80, 8083), mock.Mock(poll=mock.Mock(return_value=1)), log)

    # when / then
    with pytest.raises(OpenError, match="svc/optimize exited: connection lost"):
        forward.wait([dead], poll_seconds=0)


def test_should_try_the_next_clipboard_tool_when_the_first_one_fails() -> None:
    # given
    results = [completed(returncode=1), completed()]

    with (
        mock.patch("loadtestctl.open.credentials.shutil.which", return_value="/usr/bin/tool"),
        mock.patch("loadtestctl.open.credentials.subprocess.run", side_effect=results) as run,
    ):
        # when
        copied = credentials.copy_to_clipboard("s3cret")

    # then
    assert copied
    assert run.call_count == 2
    # Both streams off pipes: the tools stay alive to serve the clipboard and would keep run() waiting.
    assert all(
        call.kwargs["stdout"] == subprocess.DEVNULL and call.kwargs["stderr"] == subprocess.DEVNULL
        for call in run.call_args_list
    )


def test_should_exit_with_one_when_kubectl_is_missing() -> None:
    # given
    error = FileNotFoundError(2, "No such file", "kubectl")

    with mock.patch.object(forward, "current_namespace", side_effect=error):
        # when
        exit_code, output = run_open("optimize")

    # then
    assert exit_code == 1
    assert "kubectl was not found" in output


def test_should_decode_the_first_user_password() -> None:
    # given
    secret = json.dumps({"data": {"identity-firstuser-password": base64.b64encode(b"s3cret").decode()}})

    with mock.patch(CREDENTIALS_KUBECTL, return_value=completed(secret)):
        # when
        password = credentials.read_password("c8-test-ra")

    # then
    assert password == "s3cret"


def test_should_fail_when_the_secret_has_no_password() -> None:
    # given
    with (
        mock.patch(CREDENTIALS_KUBECTL, return_value=completed(json.dumps({"data": {}}))),
        # when / then
        pytest.raises(OpenError, match="no usable key"),
    ):
        credentials.read_password("c8-test-ra")


def run_open(*args: str) -> tuple[int, str]:
    result = CliRunner().invoke(cli, ["open", *args])
    return result.exit_code, result.output


def test_should_skip_the_browser_with_no_browser() -> None:
    # given
    with (
        mock.patch.object(forward, "current_namespace", return_value="c8-test"),
        mock.patch.object(credentials, "read_password", return_value="s3cret"),
        mock.patch.object(forward, "start", return_value=[]),
        mock.patch.object(forward, "wait", side_effect=KeyboardInterrupt),
        mock.patch.object(forward, "stop"),
        mock.patch("loadtestctl.open.cli.open_browser") as open_browser,
    ):
        # when
        exit_code, output = run_open("optimize", "--no-browser", "--show-password")

    # then
    assert exit_code == 0
    assert "Password: s3cret" in output
    open_browser.assert_not_called()


def test_should_open_the_app_url_and_stop_forwards_on_ctrl_c() -> None:
    # given
    processes = [mock.Mock()]

    with (
        mock.patch.object(forward, "current_namespace", return_value="c8-test"),
        mock.patch.object(credentials, "read_password", return_value="s3cret"),
        mock.patch.object(credentials, "copy_to_clipboard", return_value=True),
        mock.patch.object(forward, "start", return_value=processes),
        mock.patch.object(forward, "wait", side_effect=KeyboardInterrupt),
        mock.patch.object(forward, "stop") as stop,
        mock.patch("loadtestctl.open.cli.open_browser") as open_browser,
    ):
        # when
        exit_code, output = run_open("operate", "-n", "c8-test")

    # then
    assert exit_code == 0
    assert "s3cret" not in output
    open_browser.assert_called_once_with("http://localhost:8080/operate")
    stop.assert_called_once_with(processes)


def test_should_exit_with_one_on_failure() -> None:
    # given
    with mock.patch.object(forward, "current_namespace", side_effect=OpenError("no namespace")):
        # when
        exit_code, output = run_open("optimize")

    # then
    assert exit_code == 1
    assert "no namespace" in output
