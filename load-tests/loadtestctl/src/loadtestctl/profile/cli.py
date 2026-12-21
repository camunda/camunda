import shlex
from pathlib import Path

import click

from loadtestctl.options import option

from .profiler import EVENTS
from .profiler import ProfileError
from .profiler import ProfileRequest
from .profiler import log
from .profiler import profile

PROFILE_HELP = (
    "Profile the Java process of a pod with async-profiler and copy the HTML flame graph to the output directory. "
    "Uses the current kubectl context and namespace."
)

PROFILE_EPILOG = """\b
Output:
  Progress is logged to stderr. On success `report=<path>` is printed to stdout and the exit code is 0,
  otherwise the exit code is 1. The profiler and the report are removed from the pod in both cases.

\b
Examples:
  loadtestctl profile camunda-0
  loadtestctl profile camunda-0 --event wall --duration 200
  loadtestctl profile camunda-1 --event alloc --prefix flamegraph-my-test- --output-dir profiling/camunda-1
  loadtestctl profile camunda-0 --profiler-options "--minwidth 0.5 --title 'My title'"

\b
Profiler options:
  See https://github.com/async-profiler/async-profiler/blob/master/docs/ProfilerOptions.md.
  The wall event always adds -t to split the profile by thread.
"""


def parse_profiler_options(ctx: click.Context, param: click.Parameter, value: str) -> tuple[str, ...]:
    try:
        return tuple(shlex.split(value))
    except ValueError as error:
        raise click.BadParameter(str(error)) from error


@click.command("profile", help=PROFILE_HELP, epilog=PROFILE_EPILOG)
@click.argument("pod")
@option("-e", "--event", type=click.Choice(EVENTS), default="cpu", show_default=True, help="async-profiler event.")
@option(
    "-d",
    "--duration",
    type=click.IntRange(min=1),
    default=100,
    show_default=True,
    envvar=["LOADTESTCTL_PROFILE_DURATION", "PROFILING_DURATION"],
    help="Profiling duration in seconds.",
)
@option(
    "-p",
    "--prefix",
    default="flamegraph-",
    show_default=True,
    help="File name prefix of the report, which is named <prefix><event>.html.",
)
@option(
    "-o",
    "--output-dir",
    type=click.Path(file_okay=False, path_type=Path),
    default="profiling",
    show_default=True,
    envvar=["LOADTESTCTL_PROFILE_OUTPUT_DIR", "OUTPUT_DIR"],
    help="Local directory the report is copied to. Created if missing.",
)
@option(
    "--profiler-options",
    default="",
    callback=parse_profiler_options,
    help="Additional async-profiler flags, split like a shell command line, for example '-t --minwidth 0.5'.",
)
def profile_command(
    pod: str, event: str, duration: int, prefix: str, output_dir: Path, profiler_options: tuple[str, ...]
) -> None:
    request = ProfileRequest(
        pod=pod,
        event=event,
        duration=duration,
        prefix=prefix,
        output_dir=output_dir,
        profiler_options=profiler_options,
    )
    try:
        report = profile(request)
    except ProfileError as error:
        log(f"Error: {error}")
        raise click.exceptions.Exit(1) from error
    click.echo(f"report={report}")
