"""The login of the first user, read from the load test's secret."""

import base64
import json
import shutil
import subprocess

from loadtestctl.verify.context import kubectl

from .apps import FIRST_USER_SECRET_KEY
from .forward import OpenError

SECRET_NAME = "camunda-credentials"
CLIPBOARDS = (["wl-copy"], ["xclip", "-selection", "clipboard"], ["pbcopy"])


def read_password(namespace: str) -> str:
    result = kubectl("get", "secret", SECRET_NAME, "-n", namespace, "-o", "json")
    if result.returncode != 0:
        raise OpenError(f"Could not read secret {SECRET_NAME}: {result.stderr.strip()}")
    try:
        return base64.b64decode(json.loads(result.stdout)["data"][FIRST_USER_SECRET_KEY]).decode()
    except (KeyError, TypeError, ValueError) as error:
        raise OpenError(f"Secret {SECRET_NAME} has no usable key {FIRST_USER_SECRET_KEY}") from error


def copy_to_clipboard(text: str) -> bool:
    for command in CLIPBOARDS:
        # Try every installed tool: wl-copy is also installed on X11 desktops, where it fails and xclip works.
        # Output goes to DEVNULL, not a pipe: xclip and wl-copy stay alive to serve the clipboard and a pipe
        # they inherit would keep run() waiting until the clipboard is replaced.
        if shutil.which(command[0]) and (
            subprocess.run(
                command,
                input=text,
                text=True,
                check=False,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
            ).returncode
            == 0
        ):
            return True
    return False


def password_command(namespace: str) -> str:
    return (
        f"kubectl get secret {SECRET_NAME} -n {namespace} -o jsonpath='{{.data.{FIRST_USER_SECRET_KEY}}}' | base64 -d"
    )
