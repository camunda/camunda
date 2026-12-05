import click

from .profiles import profiles
from .tenant_report import report


@click.group(name="physical-tenants", help="Prepare and report on physical tenant load tests.")
def physical_tenants() -> None:
    pass


physical_tenants.add_command(profiles)
physical_tenants.add_command(report)
