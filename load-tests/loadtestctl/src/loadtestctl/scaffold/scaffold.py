import datetime
import hashlib
import math
import os
import re
import shutil
import subprocess
import sys
import time
from collections.abc import Callable
from collections.abc import Sequence
from dataclasses import dataclass
from pathlib import Path

from .versions import RDBMS_STORAGE
from .versions import SetupVersion

# The zones with load test nodes, listed with:
# kubectl get nodes -o jsonpath='{range .items[*]}{.metadata.labels.topology\.kubernetes\.io\/zone}{"\n"}{end}' | sort -u
ZONES = ("europe-west1-b", "europe-west1-c", "europe-west1-d")

ZONE_PATTERN = re.compile(r"[a-z]+-[a-z]+[0-9]+-[a-z]")
NAMESPACE_PATTERN = re.compile(r"[a-z0-9]([-a-z0-9]*[a-z0-9])?")

PLATFORM_CHART = "camunda/camunda-platform"
DIRECT_JDBC_URL = "jdbc:postgresql://postgresql-rw:5432/camunda"
# pgjdbc's server-side prepared statements do not survive PgBouncer's transaction-mode connection swapping.
POOLER_JDBC_URL = "jdbc:postgresql://postgresql-pooler:5432/camunda?prepareThreshold=0"


class ScaffoldError(Exception):
    pass


def log(message: str) -> None:
    print(message, file=sys.stderr, flush=True)


@dataclass(frozen=True)
class ScaffoldRequest:
    version: SetupVersion
    namespace: str
    secondary_storage: str
    ttl_days: int
    enable_optimize: bool
    use_pgbouncer: bool
    availability_zone: str
    author: str
    deadline_date: datetime.date


def normalize_namespace(raw: str) -> str:
    """Adds the c8- prefix if missing and validates the result as a Kubernetes DNS-1123 label."""
    namespace = raw
    if not namespace.startswith("c8-"):
        namespace = f"c8-{namespace}"
        log(f"Namespace prefix added: {namespace}")
    if not NAMESPACE_PATTERN.fullmatch(namespace):
        raise ScaffoldError(
            f"namespace '{namespace}' is not a valid Kubernetes DNS-1123 label. "
            "Allowed: lowercase letters, digits, '-'. Must start and end with an alphanumeric."
        )
    if len(namespace) > 63:
        raise ScaffoldError(
            f"namespace '{namespace}' is {len(namespace)} characters; Kubernetes labels are capped at 63."
        )
    return namespace


def parse_bool(raw: str) -> bool:
    value = raw.lower()
    if value not in ("true", "false"):
        raise ScaffoldError(f"Invalid boolean value '{raw}'. Allowed values are: true or false")
    return value == "true"


# Far beyond any load test, and keeps the deadline date within the calendar.
MAX_TTL_DAYS = 3650


def parse_ttl(raw: str) -> int:
    if not re.fullmatch(r"[0-9]+", raw):
        raise ScaffoldError(f"TTL '{raw}' is not a number")
    ttl = int(raw)
    if ttl > MAX_TTL_DAYS:
        raise ScaffoldError(f"TTL {ttl} is above the maximum of {MAX_TTL_DAYS} days")
    return ttl


def hashmod_zone(namespace: str) -> str:
    """Derives a zone from the namespace name, so a namespace lands in the same zone on every scaffold.

    Hashes the name with a trailing newline, as the shell version did with `echo | md5sum`, so existing
    namespaces keep their zone.
    """
    checksum = hashlib.md5(f"{namespace}\n".encode(), usedforsecurity=False).hexdigest()
    return ZONES[int(checksum, 16) % len(ZONES)]


def sanitize_k8s_label(raw: str) -> str:
    value = re.sub(r"[^A-Za-z0-9_.-]", "-", raw)
    value = re.sub(r"^[^A-Za-z0-9]+", "", value)[:63]
    value = re.sub(r"[^A-Za-z0-9]+$", "", value)
    return value or "unknown"


def git_author() -> str:
    """The author label: GIT_AUTHOR if set, otherwise the sanitized git user name."""
    if author := os.environ.get("GIT_AUTHOR"):
        return author
    try:
        result = subprocess.run(["git", "config", "user.name"], capture_output=True, text=True, check=False)
    except OSError:
        return "unknown"
    name = result.stdout.strip() if result.returncode == 0 else "unknown"
    return sanitize_k8s_label(name)


def copy_file(source: Path, target_dir: Path) -> None:
    if not source.is_file():
        raise ScaffoldError(f"Missing setup file: {source}")
    shutil.copy2(source, target_dir / source.name)
    log(f"Copied {source} -> {target_dir / source.name}")


def copy_setup_files(request: ScaffoldRequest, setup_dir: Path, target: Path) -> None:
    """Copies only the files the namespace's storage and Optimize setting use into its folder."""
    version_dir = setup_dir / request.version.name
    values_dir = version_dir / "values"
    storage = request.secondary_storage

    copy_file(version_dir / "Makefile", target)
    if not (setup_dir / "charts").is_dir():
        raise ScaffoldError(f"Missing setup folder: {setup_dir / 'charts'}")
    shutil.copytree(setup_dir / "charts", target / "charts", symlinks=True, dirs_exist_ok=True)
    log(f"Copied {setup_dir / 'charts'} -> {target / 'charts'}")
    copy_file(values_dir / "camunda-platform-override-values.yaml", target)
    copy_file(setup_dir / "scenarios" / "load-tester-values-defaults.yaml", target)
    copy_file(values_dir / "values-stable.yaml", target)
    copy_file(setup_dir / "scenarios" / "load-tester-values-realistic-benchmark.yaml", target)
    copy_file(values_dir / "camunda-platform-values-defaults.yaml", target)
    copy_file(values_dir / f"camunda-platform-values-{storage}.yaml", target)
    # Their presence in the namespace folder is what lets the Makefile accept dual_region=true.
    for dual_region_file in sorted(values_dir.glob("camunda-platform-values-dual-region*.yaml")):
        copy_file(dual_region_file, target)

    if storage in RDBMS_STORAGE:
        copy_file(values_dir / "camunda-platform-values-rdbms.yaml", target)
        if storage == "postgresql" and request.use_pgbouncer:
            postgresql_values = target / "camunda-platform-values-postgresql.yaml"
            postgresql_values.write_text(postgresql_values.read_text().replace(DIRECT_JDBC_URL, POOLER_JDBC_URL))
        database_file = version_dir / "databases" / f"{storage}.yaml"
        if database_file.is_file():
            (target / "databases").mkdir(exist_ok=True)
            copy_file(database_file, target / "databases")

    if request.enable_optimize:
        copy_file(values_dir / "camunda-platform-values-optimize.yaml", target)
        if storage == "opensearch":
            # 8.8 ships no OpenSearch configuration for Optimize.
            optimize_opensearch = values_dir / "camunda-platform-values-optimize-opensearch.yaml"
            if optimize_opensearch.is_file():
                copy_file(optimize_opensearch, target)
        else:
            # Elasticsearch storage uses it on 8.7; any other storage runs Optimize on its own Elasticsearch.
            copy_file(values_dir / "camunda-platform-values-optimize-elasticsearch.yaml", target)


def replace_placeholders(path: Path, replacements: dict[str, str]) -> None:
    content = path.read_text()
    for placeholder, value in replacements.items():
        content = content.replace(placeholder, value)
    path.write_text(content)


def bake_values(request: ScaffoldRequest, target: Path) -> None:
    replace_placeholders(
        target / "Makefile",
        {
            "__NAMESPACE__": request.namespace,
            "__STORAGE_TYPE__": request.secondary_storage,
            "__ENABLE_OPTIMIZE__": str(request.enable_optimize).lower(),
        },
    )
    for values_file in sorted([*target.glob("*.yaml"), *target.glob("databases/*.yaml")]):
        replace_placeholders(
            values_file,
            {
                "__NAMESPACE__": request.namespace,
                "__AVAILABILITY_ZONE__": request.availability_zone,
                "__AUTHOR__": request.author,
            },
        )


def yaml_bool(value: bool) -> str:
    return str(value).lower()


def render_load_test_setup_values(request: ScaffoldRequest) -> str:
    """Renders load-test-setup-values.yaml, the per-namespace values of the load-test-setup chart."""
    storage = request.secondary_storage
    zone = request.availability_zone
    author = request.author
    is_87 = request.version.name == "stable-87"

    # Optimize needs Elasticsearch or OpenSearch; with any other storage it runs on its own Elasticsearch.
    elasticsearch_enabled = storage == "elasticsearch" or (
        request.enable_optimize and storage not in ("elasticsearch", "opensearch")
    )
    opensearch_enabled = storage == "opensearch"
    es_uri = ""
    if opensearch_enabled:
        es_uri = "http://opensearch:9200"
    elif elasticsearch_enabled:
        es_uri = "http://elasticsearch-es-http:9200"
    # The exporter is only useful when there is an Elasticsearch or OpenSearch cluster to scrape.
    exporter_enabled = elasticsearch_enabled or opensearch_enabled

    out = [
        "# Propagated to the camunda-load-tests (load-tester) subchart via Helm global",
        "# coalescing.",
        "global:",
        "  commonLabels:",
        f'    camunda.io/created-by: "{author}"',
        "  nodeSelector:",
        f"    topology.kubernetes.io/zone: {zone}",
    ]
    if is_87:
        out += ["  # 8.7 doesn't have a REST API", "  performReadBenchmarks: false"]
    out += [
        "",
        f'name: "{request.namespace}"',
        f'author: "{author}"',
        f'deadlineDate: "{request.deadline_date.isoformat()}"',
        f"topologyZone: {zone}",
        "",
    ]
    if is_87:
        out += [
            'camundaManagementUrl: "http://zeebe-gateway:9600"',
            "",
            "loadTest:",
            "  client:",
            "    oidc:",
            "      # The OAuth parameters between 8.7 and > 8.7 are quite different.",
            '      # The "load test setup" Helm Chart defaults to the > 8.7 settings, which',
            "      # are overridden here.",
            "      clientId: zeebe",
            "      zeebeRestAddress: http://zeebe-gateway:8080",
            "      zeebeGrpcAddress: http://zeebe-gateway:26500",
            "      authorizationAudience: zeebe-api",
            "      secret:",
            "        # We need to provision a specific secret through Identity/Keycloak",
            "        key: identity-zeebe-client-token",
            "",
        ]
    out += [
        "elasticsearch:",
        "  # Elasticsearch settings are configured through the options from",
        "  # charts/load-test-setup/values.yaml",
        f"  enabled: {yaml_bool(elasticsearch_enabled)}",
        "",
    ]
    if elasticsearch_enabled and request.version.elasticsearch_version:
        out += [f'  version: "{request.version.elasticsearch_version}"', ""]
    out += [
        "opensearch:",
        f"  enabled: {yaml_bool(opensearch_enabled)}",
        "",
        "  nodeSelector:",
        f'    topology.kubernetes.io/zone: "{zone}"',
    ]
    if es_uri:
        out += ["metricsExporter:", "  database:", f'    url: "{es_uri}"', ""]
    out += ["prometheus-elasticsearch-exporter:", f"  enabled: {yaml_bool(exporter_enabled)}"]
    if exporter_enabled:
        out += [
            "  es:",
            f'    uri: "{es_uri}"',
            "",
            "  commonLabels:",
            f'    camunda.io/created-by: "{author}"',
            "",
            "  nodeSelector:",
            f'    topology.kubernetes.io/zone: "{zone}"',
        ]
    out += ["postgresql:", f"  enabled: {yaml_bool(storage == 'postgresql')}"]
    if request.use_pgbouncer:
        out += ["  pooler:", "    enabled: true"]
    return "\n".join(out) + "\n"


Runner = Callable[[Sequence[str]], int]


def run_command(command: Sequence[str]) -> int:
    try:
        return subprocess.run(command, check=False).returncode
    except OSError as error:
        raise ScaffoldError(f"Could not run {command[0]}: {error}") from error


def env_number(name: str, default: str, minimum: float) -> float:
    raw = os.environ.get(name, default)
    try:
        value = float(raw)
    except ValueError:
        raise ScaffoldError(f"{name} must be a number, got '{raw}'") from None
    if not math.isfinite(value) or value < minimum:
        raise ScaffoldError(f"{name} must be at least {minimum:g}, got '{raw}'")
    return value


def retry_with_backoff(
    command: Sequence[str],
    run: Runner = run_command,
    cleanup: Callable[[], None] | None = None,
    sleep: Callable[[float], None] = time.sleep,
) -> None:
    """Runs a command, retrying it with exponential backoff to ride out transient network errors.

    Tuned through RETRY_MAX_ATTEMPTS and RETRY_BASE_DELAY_SECONDS. cleanup undoes a failed attempt's
    partial state before the next one, for example the directory a killed `helm pull --untar` left behind.
    """
    attempts = env_number("RETRY_MAX_ATTEMPTS", "4", minimum=1)
    if not attempts.is_integer():
        raise ScaffoldError(f"RETRY_MAX_ATTEMPTS must be a whole number, got '{attempts:g}'")
    max_attempts = int(attempts)
    delay = env_number("RETRY_BASE_DELAY_SECONDS", "5", minimum=0)
    command_line = " ".join(command)
    for attempt in range(1, max_attempts + 1):
        status = run(command)
        if status == 0:
            return
        if attempt >= max_attempts:
            raise ScaffoldError(f"Command failed after {attempt} attempt(s), giving up (exit {status}): {command_line}")
        log(f"Attempt {attempt}/{max_attempts} failed (exit {status}); retrying in {delay:g}s: {command_line}")
        if cleanup is not None:
            cleanup()
        sleep(delay)
        delay *= 2


def pull_platform_chart(version: str, untar_dir: Path, run: Runner = run_command) -> None:
    dest = untar_dir / "camunda-platform"
    retry_with_backoff(
        ["helm", "pull", PLATFORM_CHART, "--untar", "--untardir", str(untar_dir), "--version", version],
        run=run,
        cleanup=lambda: shutil.rmtree(dest, ignore_errors=True),
    )


def chart_cache_dir() -> Path | None:
    value = os.environ.get("LOAD_TEST_CHART_CACHE_DIR", "")
    return Path(value) if value else None


def warm_platform_chart_cache(version: SetupVersion, run: Runner = run_command) -> None:
    """Pulls the version's platform chart into LOAD_TEST_CHART_CACHE_DIR, for the golden file tests."""
    cache = chart_cache_dir()
    if cache is None:
        raise ScaffoldError("--warm-platform-chart-cache requires LOAD_TEST_CHART_CACHE_DIR to be set.")
    chart_version = version.camunda_platform_helm_chart_version
    if (cache / chart_version / "camunda-platform").is_dir():
        return
    log(f"Pre-pulling camunda-platform {chart_version} for {version.name}...")
    pull_platform_chart(chart_version, cache / chart_version, run)


def fetch_charts(request: ScaffoldRequest, target: Path, run: Runner = run_command) -> None:
    """Puts the platform chart and the load-test-setup chart dependencies into the namespace folder.

    LOAD_TEST_CHART_CACHE_DIR, set by the golden file tests, supplies both from a pre-warmed cache, and
    LOAD_TEST_SKIP_REPO_UPDATE skips the repository update they already did once.
    """
    if os.environ.get("LOAD_TEST_SKIP_REPO_UPDATE", "false") != "true":
        retry_with_backoff(["helm", "repo", "add", "camunda", "https://helm.camunda.io/", "--force-update"], run)
        if request.secondary_storage == "opensearch":
            retry_with_backoff(
                [
                    "helm",
                    "repo",
                    "add",
                    "opensearch",
                    "https://opensearch-project.github.io/helm-charts/",
                    "--force-update",
                ],
                run,
            )
        retry_with_backoff(["helm", "repo", "update"], run)

    charts = target / "charts"
    chart_version = request.version.camunda_platform_helm_chart_version
    cache = chart_cache_dir()

    platform_cache = cache / chart_version / "camunda-platform" if cache else None
    if platform_cache is not None and platform_cache.is_dir():
        log(f"Using pre-warmed camunda-platform {chart_version} chart from cache...")
        shutil.rmtree(charts / "camunda-platform", ignore_errors=True)
        shutil.copytree(platform_cache, charts / "camunda-platform", symlinks=True)
    else:
        log(f"Pulling Camunda Platform Helm Chart: {chart_version}")
        pull_platform_chart(chart_version, charts, run)

    deps_cache = cache / "load-test-setup-deps" if cache else None
    if deps_cache is not None and deps_cache.is_dir():
        log("Using pre-warmed load-test-setup subchart dependencies from cache...")
        shutil.rmtree(charts / "load-test-setup" / "charts", ignore_errors=True)
        shutil.copytree(deps_cache, charts / "load-test-setup" / "charts", symlinks=True)
    else:
        log("Resolving load-test-setup subchart dependencies...")
        retry_with_backoff(["helm", "dependency", "update", str(charts / "load-test-setup")], run)


def scaffold(request: ScaffoldRequest, setup_dir: Path, run: Runner = run_command) -> Path:
    """Creates the namespace folder under setup_dir, with its Makefile, values files and charts.

    The cluster is unchanged: `make install` creates the namespace and its credentials.
    """
    target = setup_dir / request.namespace
    log(f"Creating new load test in: {target}")
    target.mkdir(parents=True, exist_ok=True)

    copy_setup_files(request, setup_dir, target)
    bake_values(request, target)
    (target / "load-test-setup-values.yaml").write_text(render_load_test_setup_values(request))
    fetch_charts(request, target, run)
    return target
