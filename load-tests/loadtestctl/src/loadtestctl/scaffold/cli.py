import datetime
from pathlib import Path

import click

from loadtestctl.options import option

from .scaffold import ZONE_PATTERN
from .scaffold import ScaffoldError
from .scaffold import ScaffoldRequest
from .scaffold import git_author
from .scaffold import hashmod_zone
from .scaffold import log
from .scaffold import normalize_namespace
from .scaffold import parse_bool
from .scaffold import parse_ttl
from .scaffold import scaffold
from .scaffold import warm_platform_chart_cache as warm_chart_cache
from .versions import VERSION_NAMES
from .versions import VERSIONS
from .versions import get_version

# load-tests/loadtestctl/src/loadtestctl/scaffold/cli.py -> load-tests/setup
DEFAULT_SETUP_DIR = Path(__file__).resolve().parents[4] / "setup"
DEFAULT_STORAGE = "elasticsearch"
DEFAULT_TTL_DAYS = "1"
DEFAULT_ENABLE_OPTIMIZE = "true"

SCAFFOLD_HELP = """Scaffold the folder of a load test namespace: Makefile, values files and charts.

\b
Arguments:
  NAMESPACE          Base namespace name. Prefixed with "c8-" if missing.
  SECONDARY_STORAGE  Secondary storage, allowed values depend on --target-version (see below).
                     Default: elasticsearch.
  TTL_DAYS           Namespace TTL in days. Default: 1.
  ENABLE_OPTIMIZE    true or false. Default: true. Ignored without secondary storage.

The cluster is unchanged: the namespace and its credentials are created on the first `make install`.
"""


def scaffold_epilog() -> str:
    storage = "\n".join(f"  {version.name:<12} {' '.join(version.allowed_storage)}" for version in VERSIONS)
    return f"""\b
Secondary storage per version:
{storage}

\b
Output:
  Progress is logged to stderr. On success `directory=<path>` of the new folder is printed to stdout,
  or appended to --result-file if given.

\b
Examples:
  loadtestctl scaffold demo
  loadtestctl scaffold perf elasticsearch 3 true
  loadtestctl scaffold perf postgresql 3 true --use-pgbouncer
  loadtestctl scaffold --target-version stable-89 perf opensearch
"""


def validate_zone(_ctx: click.Context, _param: click.Parameter, value: str | None) -> str | None:
    if value is not None and not ZONE_PATTERN.fullmatch(value):
        raise click.BadParameter(f"requires a zone such as europe-west1-b, got '{value}'.")
    return value


def report_result(directory: Path, result_file: Path | None) -> None:
    line = f"directory={directory}"
    if result_file is None:
        click.echo(line)
        return
    try:
        with result_file.open("a", encoding="utf-8") as file:
            file.write(f"{line}\n")
    except OSError as error:
        raise click.ClickException(f"Could not write result file '{result_file}': {error}") from error


@click.command(name="scaffold", help=SCAFFOLD_HELP, epilog=scaffold_epilog())
@click.argument("namespace", required=False)
@click.argument("secondary_storage", required=False, default=DEFAULT_STORAGE)
@click.argument("ttl_days", required=False, default=DEFAULT_TTL_DAYS)
@click.argument("enable_optimize", required=False, default=DEFAULT_ENABLE_OPTIMIZE)
@option(
    "-t",
    "--target-version",
    type=click.Choice(VERSION_NAMES),
    default="main",
    show_default=True,
    help="Versioned setup folder to scaffold from.",
)
@option(
    "--use-pgbouncer",
    is_flag=True,
    help="Route Postgres traffic through a CNPG Pooler (PgBouncer, transaction pooling) instead of the "
    "Cluster's `-rw` Service. Requires postgresql. See charts/load-test-setup/README.md.",
)
@option(
    "--availability-zone",
    callback=validate_zone,
    help="Pin the workloads to this zone, for example europe-west1-b, instead of the zone derived from the "
    "namespace name. Use it where two namespaces must not share a zone, such as a dual region load test.",
)
@option(
    "--setup-dir",
    type=click.Path(exists=True, file_okay=False, path_type=Path),
    default=DEFAULT_SETUP_DIR,
    show_default=True,
    help="The load-tests/setup folder; the namespace folder is created in it.",
)
@option(
    "--result-file",
    type=click.Path(dir_okay=False, path_type=Path),
    help="Append `directory=<path>` to this file instead of printing it, for example $GITHUB_OUTPUT.",
)
@click.option("--list-versions", is_flag=True, hidden=True, help="Print the versions and exit.")
@click.option(
    "--warm-platform-chart-cache",
    is_flag=True,
    hidden=True,
    help="Pull the platform chart of --target-version into LOAD_TEST_CHART_CACHE_DIR and exit.",
)
def scaffold_command(
    namespace: str | None,
    secondary_storage: str,
    ttl_days: str,
    enable_optimize: str,
    target_version: str,
    use_pgbouncer: bool,
    availability_zone: str | None,
    setup_dir: Path,
    result_file: Path | None,
    list_versions: bool,
    warm_platform_chart_cache: bool,
) -> None:
    version = get_version(target_version)
    try:
        if list_versions:
            click.echo(" ".join(VERSION_NAMES))
            return
        if warm_platform_chart_cache:
            warm_chart_cache(version)
            return
        if not namespace:
            raise click.UsageError("Missing namespace name.")
        # An empty argument takes its default, as with the former script: the deploy workflow passes all four.
        secondary_storage = secondary_storage or DEFAULT_STORAGE
        ttl_days = ttl_days or DEFAULT_TTL_DAYS
        enable_optimize = enable_optimize or DEFAULT_ENABLE_OPTIMIZE

        if secondary_storage not in version.allowed_storage:
            raise ScaffoldError(
                f"Invalid secondary storage type '{secondary_storage}' for {version.name}. "
                f"Allowed values are: {','.join(version.allowed_storage)}"
            )
        if use_pgbouncer and secondary_storage != "postgresql":
            raise ScaffoldError(f"--use-pgbouncer requires secondary_storage=postgresql (got: {secondary_storage}).")
        normalized = normalize_namespace(namespace)
        ttl = parse_ttl(ttl_days)
        optimize = parse_bool(enable_optimize)
        if optimize and secondary_storage == "none":
            log("Optimize requires a secondary storage backend; forcefully disabling Optimize.")
            optimize = False

        request = ScaffoldRequest(
            version=version,
            namespace=normalized,
            secondary_storage=secondary_storage,
            ttl_days=ttl,
            enable_optimize=optimize,
            use_pgbouncer=use_pgbouncer,
            # Deterministic, so a namespace re-scaffolded after its TTL deletion lands in the same zone.
            availability_zone=availability_zone or hashmod_zone(normalized),
            author=git_author(),
            deadline_date=datetime.datetime.now().astimezone().date() + datetime.timedelta(days=ttl),
        )
        target = scaffold(request, setup_dir)
    except ScaffoldError as error:
        raise click.ClickException(str(error)) from error

    log("")
    log("Scaffolding complete. Next steps:")
    log(f"  cd {target}")
    log("  make install")
    log("")
    log(
        f"Deadline: {request.deadline_date.isoformat()} (TTL = {ttl} day(s)). To extend, edit deadlineDate in "
        "load-test-setup-values.yaml and run `make install-load-test-setup`."
    )
    report_result(target, result_file)
