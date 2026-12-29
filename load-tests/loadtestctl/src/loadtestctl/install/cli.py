import shlex
import subprocess
import sys
from pathlib import Path
from typing import Any

import click

from loadtestctl.options import option
from loadtestctl.report.cli import NamespaceType

from .make_arguments import InstallInputs
from .make_arguments import make_arguments

# The repository's load-tests/setup folder: the project is installed in editable mode by `uv run`.
DEFAULT_SETUP_DIR = Path(__file__).resolve().parents[4] / "setup"

INSTALL_HELP = (
    "Install the Camunda platform and the load test of a scaffolded load test folder with `make`, "
    "with the Helm flags for the images and options of a load test run."
)

INSTALL_EPILOG = """\b
Runs `make <target> ...` in <setup-dir>/<namespace>, which `newLoadTest.sh` scaffolds. The make
output goes to stdout and stderr, and the exit code is the one of make. The command line is logged
to stderr first.

\b
Examples:
  loadtestctl install c8-ck-test --image-tag 8.10.0 --image-repository camunda \\
    --image-registry docker.io --camunda-repository camunda/camunda \\
    --optimize-repository camunda/optimize --orchestration-tag 8.10.0
"""


def log(message: str) -> None:
    print(message, file=sys.stderr, flush=True)


def run_make(directory: Path, arguments: list[str]) -> int:
    command = ["make", *arguments]
    log(f"Running in {directory}: {shlex.join(command)}")
    try:
        return subprocess.run(command, cwd=directory, check=False).returncode
    except FileNotFoundError as error:
        raise click.ClickException(f"Could not run make: {error}") from error


@click.command("install", help=INSTALL_HELP, epilog=INSTALL_EPILOG)
@click.argument("namespace", type=NamespaceType())
@option(
    "--target",
    type=click.Choice(["install", "install-stable"]),
    default="install",
    show_default=True,
    help="Make target to run. install-stable schedules the pods on stable VMs.",
)
@option("--image-tag", required=True, help="Tag of the images built or selected for this run.")
@option("--image-repository", required=True, help="Repository of the load tester (starter and worker) images.")
@option("--image-registry", required=True, help="Registry of the orchestration and Optimize images.")
@option("--camunda-repository", required=True, help="Repository of the orchestration image.")
@option(
    "--optimize-repository",
    required=True,
    help="Repository of the Optimize image, used for a custom build without --optimize-tag.",
)
@option(
    "--enable-optimize",
    type=click.BOOL,
    default=False,
    show_default=True,
    help="Whether Optimize is part of the deployment.",
)
@option(
    "--metrics-exporter-built",
    type=click.BOOL,
    default=False,
    show_default=True,
    help="Whether the metrics exporter image was built with --image-tag. Otherwise the chart keeps `latest`.",
)
@option("--chaos", type=click.BOOL, default=False, show_default=True, help="Whether to enable the chaos killer.")
@option(
    "--physical-tenant-count",
    type=click.IntRange(min=0),
    default=0,
    show_default=True,
    help="Number of extra physical tenants (pt1..ptN). 0 disables them.",
)
@option("--optimize-tag", default="", help="Docker Hub Optimize tag. Empty uses the image built for this run.")
@option(
    "--orchestration-tag",
    default="",
    help="Docker Hub orchestration tag. Empty uses --image-tag, the tag of a custom build.",
)
@option("--identity-tag", default="", help="Identity image tag. Empty keeps the chart default.")
@option("--connectors-tag", default="", help="Connectors image tag. Empty keeps the chart default.")
@option(
    "--physical-tenant-profiles",
    default="",
    help='Per tenant "<starter-rate>:<worker-replicas>" entries for pt1..ptN, separated by spaces.',
)
@option("--load-test-load", default="", help="Extra Helm flags for the load tester chart.")
@option("--platform-helm-values", default="", help="Extra Helm flags for the Camunda platform chart.")
@option("--load-test-setup-helm-values", default="", help="Extra Helm flags for the load test setup chart.")
@option("--scenario", default="", help="Workload scenario to run. Empty keeps the setup default.")
@option(
    "--dual-region",
    is_flag=True,
    default=False,
    help="Install one half of a dual region cluster. The namespace must end in -ra or -rb.",
)
@option(
    "--setup-dir",
    type=click.Path(file_okay=False, path_type=Path),
    default=DEFAULT_SETUP_DIR,
    show_default="load-tests/setup of this repository",
    help="Folder that holds the scaffolded load test folders.",
)
def install(setup_dir: Path, **inputs: Any) -> None:
    install_inputs = InstallInputs(**inputs)
    directory = setup_dir / install_inputs.namespace
    if not directory.is_dir():
        raise click.ClickException(f"Load test folder {directory} does not exist. Scaffold it with newLoadTest.sh.")

    returncode = run_make(directory, make_arguments(install_inputs))
    if returncode != 0:
        raise click.exceptions.Exit(returncode)
