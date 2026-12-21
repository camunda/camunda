import click

from .open.cli import open_command
from .physical_tenants.cli import physical_tenants
from .prometheus.cli import prometheus
from .report.cli import report
from .scaffold.cli import scaffold_command
from .verify.cli import verify


@click.group(
    context_settings={"auto_envvar_prefix": "LOADTESTCTL"},
    help="A helper CLI for controlling and operating on load tests",
    epilog="\b\nExamples:\n  loadtestctl report c8-ck-baseline-20260814 --duration-seconds 1800\n  loadtestctl verify c8-ck-baseline-20260814",
)
def cli() -> None:
    pass


cli.add_command(open_command)
cli.add_command(physical_tenants)
cli.add_command(prometheus)
cli.add_command(report)
cli.add_command(scaffold_command)
cli.add_command(verify)


def main() -> None:
    cli()
