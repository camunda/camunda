from datetime import date
from datetime import datetime
from pathlib import Path

import click

from loadtestctl.options import option
from loadtestctl.verify.context import log

from .namespaces import ISO_DATE
from .namespaces import CleanupError
from .namespaces import clean_up

CLEANUP_HELP = (
    "Delete the load test namespaces whose `deadline-date` label is on or before a date, together with their "
    "Keycloak instance and secrets in the keycloak-operator namespace. Runs as a dry-run unless --execute is given."
)

CLEANUP_EPILOG = """\b
Output:
  Progress is logged to stderr. The result is the NAMESPACES and STATS outputs for the Slack notification, in the
  multi-line `$GITHUB_OUTPUT` syntax (`NAME<<EOF ... EOF`). It is printed to stdout, or appended to --result-file
  if given. In a dry-run they list what would be deleted. The exit code is 1 if a namespace could not be listed
  or deleted.

\b
Examples:
  loadtestctl cleanup
  loadtestctl cleanup --date 2026-12-31
  loadtestctl cleanup --execute --result-file "$GITHUB_OUTPUT"
"""


def parse_date(value: str | None) -> date | None:
    if not value:
        return None
    try:
        if not ISO_DATE.fullmatch(value):
            raise ValueError(value)
        return date.fromisoformat(value)
    except ValueError:
        raise click.BadParameter(f"'{value}' is not a date in the format YYYY-MM-DD.") from None


def write_result(output: str, result_file: Path | None) -> None:
    if result_file is None:
        click.echo(output, nl=False)
        return
    try:
        with result_file.open("a", encoding="utf-8") as file:
            file.write(output)
    except OSError as error:
        # The namespaces may already be deleted: print the outputs for the log, and fail the step so the
        # Slack notification does not report an empty result.
        log(f"Could not write result file '{result_file}': {error}")
        click.echo(output, nl=False)
        raise click.exceptions.Exit(1) from error


@click.command("cleanup", help=CLEANUP_HELP, epilog=CLEANUP_EPILOG)
@option(
    "--date",
    "cutoff",
    envvar="LOADTESTCTL_CLEANUP_DATE",
    callback=lambda _ctx, _param, value: parse_date(value),
    help="Delete the namespaces with a deadline on or before this date (YYYY-MM-DD). Default: today.",
)
# Only on the command line: a variable inherited from the environment must not turn a dry-run into a deletion.
@click.option(
    "--execute",
    is_flag=True,
    allow_from_autoenv=False,
    help="Delete the namespaces. Without it, only list what would be deleted.",
)
@option(
    "--result-file",
    type=click.Path(dir_okay=False, path_type=Path),
    help="File to append the NAMESPACES and STATS outputs to instead of printing them, usually $GITHUB_OUTPUT.",
)
def cleanup(cutoff: date | None, execute: bool, result_file: Path | None) -> None:
    try:
        result = clean_up(cutoff or datetime.now().astimezone().date(), execute)
    except CleanupError as error:
        log(f"Error: {error}")
        raise click.exceptions.Exit(1) from error

    write_result(result.output(), result_file)
    if result.failed:
        log(f"Could not delete all resources of: {' '.join(result.failed)}")
        raise click.exceptions.Exit(1)
