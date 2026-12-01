"""Port-forwards of the services a web app needs."""

import socket
import subprocess
import tempfile
import time
from collections.abc import Sequence
from dataclasses import dataclass
from typing import IO

from loadtestctl.verify.context import kubectl

from .apps import KEYCLOAK_PORT
from .apps import KEYCLOAK_SERVICE
from .apps import App


class OpenError(Exception):
    """Opening a web app failed."""


@dataclass(frozen=True)
class Forward:
    service: str
    remote_port: int
    local_port: int


def forwards_for(app: App) -> list[Forward]:
    """The app plus Keycloak, because the OIDC login redirects through localhost:18080."""
    return [
        Forward(app.service, app.remote_port, app.local_port),
        Forward(KEYCLOAK_SERVICE, KEYCLOAK_PORT, KEYCLOAK_PORT),
    ]


def current_namespace() -> str:
    """The namespace of the current kubectl context, which is `default` when the context sets none."""
    result = kubectl("config", "view", "--minify", "-o", "jsonpath={..namespace}")
    if result.returncode != 0:
        raise OpenError(f"Could not read the current kubectl context: {result.stderr.strip()}")
    return result.stdout.strip() or "default"


def is_listening(port: int, host: str = "127.0.0.1") -> bool:
    family = socket.AF_INET6 if ":" in host else socket.AF_INET
    try:
        with socket.socket(family, socket.SOCK_STREAM) as probe:
            return probe.connect_ex((host, port)) == 0
    except OSError:
        return False


def ensure_port_free(port: int) -> None:
    """Browsers may resolve localhost to either address, so a listener on one of them is a conflict."""
    if is_listening(port) or is_listening(port, "::1"):
        raise OpenError(f"Local port {port} is already in use, is another load test open?")


@dataclass
class Running:
    forward: Forward
    process: subprocess.Popen[bytes]
    # A file instead of a pipe, as nobody reads kubectl's log while the forward runs and a full pipe would block it.
    log: IO[bytes]

    def error(self) -> str:
        self.log.seek(0)
        return self.log.read().decode(errors="replace").strip()


def start(namespace: str, forwards: Sequence[Forward], ready_timeout_seconds: float = 30.0) -> list[Running]:
    """Start the forwards, terminating all of them again when one fails to start."""
    for forward in forwards:
        ensure_port_free(forward.local_port)
    running: list[Running] = []
    try:
        for forward in forwards:
            log = tempfile.TemporaryFile()  # noqa: SIM115 closed in stop()
            process = subprocess.Popen(
                [
                    "kubectl",
                    "port-forward",
                    "-n",
                    namespace,
                    f"svc/{forward.service}",
                    f"{forward.local_port}:{forward.remote_port}",
                ],
                stdin=subprocess.DEVNULL,
                stdout=subprocess.DEVNULL,
                stderr=log,
            )
            running.append(Running(forward, process, log))
        wait_ready(running, ready_timeout_seconds)
    except BaseException:
        stop(running)
        raise
    return running


def wait_ready(running: Sequence[Running], timeout_seconds: float, poll_seconds: float = 0.2) -> None:
    """Block until every forward listens, as kubectl binds the port only once the forward works."""
    deadline = time.monotonic() + timeout_seconds
    pending = list(running)
    while pending:
        for item in pending:
            if item.process.poll() is not None:
                raise OpenError(f"Port-forward to svc/{item.forward.service} failed: {item.error()}")
        pending = [item for item in pending if not is_listening(item.forward.local_port)]
        if pending and time.monotonic() >= deadline:
            services = ", ".join(f"svc/{item.forward.service}" for item in pending)
            details = " ".join(item.error() for item in pending).strip()
            raise OpenError(f"Port-forward to {services} was not ready after {timeout_seconds:g} seconds: {details}")
        if pending:
            time.sleep(poll_seconds)


def stop(running: Sequence[Running]) -> None:
    for item in running:
        if item.process.poll() is None:
            item.process.terminate()
    for item in running:
        try:
            item.process.wait(timeout=5)
        except subprocess.TimeoutExpired:
            item.process.kill()
            item.process.wait()
        item.log.close()


def wait(running: Sequence[Running], poll_seconds: float = 1.0) -> None:
    """Block until one forward exits, which is an error because the app is then unreachable."""
    while True:
        for item in running:
            if item.process.poll() is not None:
                raise OpenError(f"Port-forward to svc/{item.forward.service} exited: {item.error()}")
        time.sleep(poll_seconds)
