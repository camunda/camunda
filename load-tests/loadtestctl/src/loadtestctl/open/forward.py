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


def ensure_port_free(port: int) -> None:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as probe:
        if probe.connect_ex(("127.0.0.1", port)) == 0:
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


def start(namespace: str, forwards: Sequence[Forward], settle_seconds: float = 2.0) -> list[Running]:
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
                stdout=subprocess.DEVNULL,
                stderr=log,
            )
            running.append(Running(forward, process, log))
        time.sleep(settle_seconds)
        for item in running:
            if item.process.poll() is not None:
                raise OpenError(f"Port-forward to svc/{item.forward.service} failed: {item.error()}")
    except BaseException:
        stop(running)
        raise
    return running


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
