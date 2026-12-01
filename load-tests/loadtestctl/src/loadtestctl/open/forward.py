"""Port-forwards of the services a web app needs."""

import socket
import subprocess
import time
from collections.abc import Sequence
from dataclasses import dataclass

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
    """The namespace of the current kubectl context."""
    result = kubectl("config", "view", "--minify", "-o", "jsonpath={..namespace}")
    namespace = result.stdout.strip()
    if result.returncode != 0 or not namespace:
        raise OpenError("The current kubectl context has no namespace, pass --namespace")
    return namespace


def ensure_port_free(port: int) -> None:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as probe:
        if probe.connect_ex(("127.0.0.1", port)) == 0:
            raise OpenError(f"Local port {port} is already in use, is another load test open?")


def start(namespace: str, forwards: Sequence[Forward], settle_seconds: float = 2.0) -> list[subprocess.Popen[bytes]]:
    """Start the forwards, terminating all of them again when one fails to start."""
    for forward in forwards:
        ensure_port_free(forward.local_port)
    processes: list[subprocess.Popen[bytes]] = []
    try:
        for forward in forwards:
            processes.append(
                subprocess.Popen(
                    [
                        "kubectl",
                        "port-forward",
                        "-n",
                        namespace,
                        f"svc/{forward.service}",
                        f"{forward.local_port}:{forward.remote_port}",
                    ],
                    stdout=subprocess.DEVNULL,
                    stderr=subprocess.PIPE,
                )
            )
        time.sleep(settle_seconds)
        for forward, process in zip(forwards, processes, strict=True):
            if process.poll() is not None:
                error = process.stderr.read().decode().strip() if process.stderr else ""
                raise OpenError(f"Port-forward to svc/{forward.service} failed: {error}")
    except BaseException:
        stop(processes)
        raise
    return processes


def stop(processes: Sequence[subprocess.Popen[bytes]]) -> None:
    for process in processes:
        if process.poll() is None:
            process.terminate()
    for process in processes:
        try:
            process.wait(timeout=5)
        except subprocess.TimeoutExpired:
            process.kill()


def wait(processes: Sequence[subprocess.Popen[bytes]], poll_seconds: float = 1.0) -> None:
    """Block until one forward exits, which is an error because the app is then unreachable."""
    while all(process.poll() is None for process in processes):
        time.sleep(poll_seconds)
    raise OpenError("A port-forward exited unexpectedly")
