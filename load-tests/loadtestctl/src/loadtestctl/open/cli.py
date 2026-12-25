import shutil
import subprocess
import sys

import click

from loadtestctl.report.cli import NamespaceType
from loadtestctl.verify.context import log

from . import credentials
from . import forward
from .apps import APPS
from .apps import FIRST_USER
from .forward import OpenError

OPEN_HELP = (
    "Port-forward a web app of a load test namespace together with Keycloak, print the login and open the browser. "
    "Runs in the foreground until Ctrl-C."
)

OPEN_EPILOG = """\b
Examples:
  loadtestctl open optimize
  loadtestctl open operate --namespace c8-ck-baseline-20260814 --no-browser

\b
Notes:
  The local ports are fixed by the OIDC redirect URIs, so two load tests cannot be open at once.
  Optimize shows "No static resource for request '/'" when its image was built without the frontend.
"""


def open_browser(url: str) -> None:
    opener = shutil.which("xdg-open") or shutil.which("open")
    if opener is None:
        log(f"No browser opener found, open {url} yourself")
        return
    # Its own session, so that Ctrl-C to stop the forwards does not kill a browser this command started.
    subprocess.Popen([opener, url], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, start_new_session=True)


def print_login(namespace: str, show_password: bool) -> None:
    password = credentials.read_password(namespace)
    log(f"Login: user '{FIRST_USER}'")
    if show_password:
        log(f"Password: {password}")
    elif credentials.copy_to_clipboard(password):
        log("Password: copied to the clipboard")
    else:
        log(f"Password: {credentials.password_command(namespace)}")


@click.command("open", help=OPEN_HELP, epilog=OPEN_EPILOG)
@click.argument("app", type=click.Choice(sorted(APPS)))
@click.option(
    "-n",
    "--namespace",
    type=NamespaceType(),
    default=None,
    help="Namespace of the load test. Defaults to the namespace of the current kubectl context.",
)
@click.option("--no-browser", is_flag=True, help="Do not open the browser.")
@click.option("--show-password", is_flag=True, help="Print the password instead of copying it to the clipboard.")
def open_command(app: str, namespace: str | None, no_browser: bool, show_password: bool) -> None:
    processes = []
    try:
        namespace = namespace or forward.current_namespace()
        target = APPS[app]
        log("Waiting for the port-forwards")
        processes = forward.start(namespace, forward.forwards_for(target))
        print_login(namespace, show_password)
        url = f"http://localhost:{target.local_port}{target.path}"
        log(f"Forwarding {namespace} {app}: {url} (Ctrl-C to stop)")
        if not no_browser:
            open_browser(url)
        forward.wait(processes)
    except FileNotFoundError as error:
        log(f"{error.filename} was not found on the PATH")
        sys.exit(1)
    except OpenError as error:
        log(str(error))
        sys.exit(1)
    except KeyboardInterrupt:
        log("Stopped")
    finally:
        forward.stop(processes)
