# owner: @camunda/reliability-testing
"""Derive the per-tenant traffic of the physical tenants load test.

Used by `.github/workflows/camunda-physical-tenants-load-test.yml`. Everything is relative to the
allowance of a tenant, the share of the cluster capacity it is entitled to:

    allowance(i) = capacity * weight(i) / sum(weights)
    rate(i)      = allowance(i) * multiplier(i)

Tenants are the default tenant and pt1..ptN; the tenant count of the workflow includes the default tenant. Roles:
  * saturating (pt1..pt<S>): offers allowance * saturating-multiplier (2 to 5 in the user stories). Pinned.
  * overridden (tenant-overrides): offers allowance * given multiplier. Pinned.
  * quiet (all others, including the default tenant): allowance * quiet-multiplier.

Pinned tenants are never rescaled. When `total-rate` is set, the quiet tenants are scaled by one
common factor so that all rates sum to it; it is an error when that cannot be reached.

The cluster capacity is the throughput at which the cluster saturates. The daily stress test
(650 PI/s with Elasticsearch, 700 PI/s without storage, 550 PI/s with other storages, `load-tests/docs/scripts/optimal.json`) is not
that: it is a regression rate chosen below the measured capacity. Until a calibration run measures the capacity, an estimate exists for
Elasticsearch, OpenSearch and PostgreSQL (ESTIMATED_GRPC_CAPACITY); for any other secondary storage it
must be given.

Worker replicas scale linearly with the rate (WORKER_REPLICAS_PER_100_PI, at least one), so workers
never limit a tenant. The daily stress tests run 3 workers (the chart default) for 650 PI/s with Elasticsearch, 700 PI/s
without secondary storage, over gRPC and REST, and for 550 PI/s with other storages, so the default ratio of 0.4
per 100 PI/s keeps margin.

The command writes the step outputs `profiles` (the physical_tenant_profiles make variable, one
rate:replicas entry per tenant), `physical-tenant-count` (the N of pt1..ptN), `default-tenant-flags`
(Helm flags of the default tenant), and a Markdown table, including the overload or within-capacity
run type, to the step summary.
"""

import math
from dataclasses import dataclass
from pathlib import Path

import click

from loadtestctl.options import option

# PI/s per secondary storage used as the gRPC capacity on the default 4 CPU sizing. A 10 tenant gRPC run
# reached 600 to 650 PI/s with a lot of backpressure, so this is closer to the saturation throughput than
# to a rate sustained without backpressure. TODO: replace with the result of a calibration run.
# OpenSearch and PostgreSQL are assumed to match Elasticsearch.
ESTIMATED_GRPC_CAPACITY = {"elasticsearch": 600.0, "opensearch": 600.0, "postgresql": 600.0}
# REST spends a quarter to a third of the CPU in Tomcat and Spring request handling (profile of a
# 10 tenant run), so the same cluster sustains less over REST. Assumed 35% less, to be calibrated.
REST_CAPACITY_FACTOR = 0.65


class InputError(ValueError):
    """The workflow inputs cannot describe a valid run."""


@dataclass
class Tenant:
    name: str
    weight: float
    allowance: float
    role: str
    multiplier: float
    rate: float
    pinned: bool
    scaled: bool = False


def parse_map(raw: str, tenants: list[str], what: str) -> dict[str, float]:
    result: dict[str, float] = {}
    for entry in filter(None, (part.strip() for part in raw.split(","))):
        name, sep, value = entry.partition("=")
        name = name.strip()
        if not sep or name not in tenants:
            raise InputError(f"{what}: unknown tenant or bad entry '{entry}' (tenants: {', '.join(tenants)})")
        if name in result:
            raise InputError(f"{what}: tenant '{name}' is listed twice")
        try:
            number = float(value)
        except ValueError:
            raise InputError(f"{what}: '{value}' is not a number in '{entry}'") from None
        if not math.isfinite(number) or number <= 0:
            raise InputError(f"{what}: value for '{name}' must be greater than 0")
        result[name] = number
    return result


def capacity_of(storage: str, given: str, rest: bool = True) -> float:
    """The given capacity, or the estimate for this storage and API."""
    if given.strip():
        return float(given)
    if storage not in ESTIMATED_GRPC_CAPACITY:
        raise InputError(
            f"cluster-capacity-rate is required for secondary storage '{storage}': no estimate exists "
            f"(only for {', '.join(ESTIMATED_GRPC_CAPACITY)}). Calibrate it first."
        )
    grpc = ESTIMATED_GRPC_CAPACITY[storage]
    return grpc * REST_CAPACITY_FACTOR if rest else grpc


def compute(
    tenant_count: int,
    saturating_count: int,
    capacity: float,
    saturating_multiplier: float,
    quiet_multiplier: float,
    weights: str,
    overrides: str,
    total_rate: float,
) -> list[Tenant]:
    if tenant_count < 0 or saturating_count < 0:
        raise InputError("tenant-count and saturating-tenant-count must not be negative")
    if saturating_count > tenant_count:
        raise InputError(
            f"saturating-tenant-count ({saturating_count}) exceeds the number of physical tenants "
            f"({tenant_count}, which is tenant-count minus the default tenant)"
        )
    if not all(math.isfinite(x) for x in (capacity, saturating_multiplier, quiet_multiplier, total_rate)):
        raise InputError("cluster-capacity-rate, the multipliers and total-rate must be finite numbers")
    if capacity < 1 or saturating_multiplier <= 0 or quiet_multiplier <= 0 or total_rate < 0:
        raise InputError(
            "cluster-capacity-rate must be at least 1, the multipliers above 0 and total-rate not negative"
        )

    names = ["default"] + [f"pt{i}" for i in range(1, tenant_count + 1)]
    weight_of = {name: 1.0 for name in names}
    weight_of.update(parse_map(weights, names, "tenant-weights"))
    override_of = parse_map(overrides, names, "tenant-overrides")
    weight_sum = sum(weight_of.values())

    tenants: list[Tenant] = []
    for name in names:
        allowance = capacity * weight_of[name] / weight_sum
        if name in override_of:
            role, multiplier, pinned = "overridden", override_of[name], True
            rate = allowance * multiplier
        elif name != "default" and int(name[2:]) <= saturating_count:
            role, multiplier, pinned = "saturating", saturating_multiplier, True
            rate = allowance * multiplier
        else:
            role, multiplier, pinned = "quiet", quiet_multiplier, False
            rate = allowance * multiplier
        tenants.append(Tenant(name, weight_of[name], allowance, role, multiplier, rate, pinned))

    if total_rate > 0:
        if total_rate != int(total_rate):
            raise InputError(f"total-rate ({total_rate:g}) must be a whole number: the starter takes whole PI/s")
        pinned_sum = sum(whole_rate(t.rate) for t in tenants if t.pinned)
        free = [t for t in tenants if not t.pinned]
        remaining = int(total_rate) - pinned_sum
        if not free and pinned_sum != int(total_rate):
            raise InputError(
                f"all tenants are pinned and offer {pinned_sum} PI/s, which differs from total-rate ({total_rate:g})"
            )
        if free and remaining <= 0:
            raise InputError(
                f"pinned tenants (saturating or overridden) offer {pinned_sum} PI/s, which is not below "
                f"total-rate ({total_rate:g}). Raise total-rate or lower the pinned load."
            )
        if free and remaining < len(free):
            raise InputError(
                f"total-rate ({total_rate:g}) leaves {remaining} PI/s for {len(free)} unpinned tenants, "
                "which need at least 1 PI/s each. Raise total-rate."
            )
        if free:
            for t, rate in zip(free, split_whole(remaining, [t.rate for t in free])):
                t.rate = float(rate)
                t.multiplier = t.rate / t.allowance
                t.scaled = True
    return tenants


def split_whole(total: int, shares: list[float]) -> list[int]:
    """Split `total` whole PI/s in proportion to `shares`, each at least 1, adding up to exactly `total`."""
    exact = [total * share / sum(shares) for share in shares]
    rates = [max(1, math.floor(value)) for value in exact]
    by_remainder = sorted(range(len(shares)), key=lambda i: exact[i] - math.floor(exact[i]), reverse=True)
    step = 0
    while sum(rates) < total:
        rates[by_remainder[step % len(rates)]] += 1
        step += 1
    while sum(rates) > total:  # the minimum of 1 can overshoot: take it back from the largest
        rates[rates.index(max(rates))] -= 1
    return rates


def whole_rate(rate: float) -> int:
    """The starter takes whole process instances per second, at least one."""
    return max(1, math.ceil(rate))


def workers(rate: int, per_100_pi: float) -> int:
    return max(1, math.ceil(rate * per_100_pi / 100))


def render(tenants: list[Tenant], capacity: float, per_100_pi: float) -> tuple[str, str, bool, str]:
    rates = {t.name: whole_rate(t.rate) for t in tenants}
    profiles = " ".join(f"{rates[t.name]}:{workers(rates[t.name], per_100_pi)}" for t in tenants if t.name != "default")
    default_flags = (
        f"--set load-tester.starter.rate={rates['default']} "
        f"--set load-tester.workers.worker.replicas={workers(rates['default'], per_100_pi)}"
    )
    total = sum(rates.values())
    overload = total >= capacity

    lines = [
        "| Tenant | Role | Weight | Multiplier | Rate (PI/s) | Offered load (% of capacity) | Workers | Derivation |",
        "| --- | --- | --- | --- | --- | --- | --- | --- |",
    ]
    for t in tenants:
        lines.append(
            f"| {t.name} | {t.role} | {t.weight:g} | {t.multiplier:.2f} | {rates[t.name]} "
            f"| {100 * rates[t.name] / capacity:.0f}% | {workers(rates[t.name], per_100_pi)} | {'scaled' if t.scaled else 'pinned' if t.pinned else 'derived'} |"
        )
    lines += [
        "",
        (
            f"Total offered load: **{total} PI/s = {100 * total / capacity:.0f}% of the cluster capacity "
            f"({capacity:g} PI/s)**."
        ),
        "Run type: **overload** (the tenants together offer at least the cluster capacity)."
        if overload
        else "Run type: **within capacity** (the tenants together offer less than the cluster capacity).",
    ]
    return profiles, default_flags, overload, "\n".join(lines)


def summary_text(capacity: float, capacity_rate: str, rest: bool, table: str) -> str:
    """The Markdown step summary, byte for byte what the workflow has always written."""
    api = "REST" if rest else "gRPC"
    source = "given" if capacity_rate.strip() else f"{api} estimate, not yet calibrated"
    return f"## Physical tenants load\n\nCluster capacity: {capacity:g} PI/s ({source}).\n\n{table}\n"


def result_lines(physical_tenant_count: int, tenant_profiles: str, default_flags: str) -> list[str]:
    """The step outputs, byte for byte what the workflow has always written."""
    return [
        f"physical-tenant-count={physical_tenant_count}",
        f"profiles={tenant_profiles}",
        f"default-tenant-flags={default_flags}",
    ]


def write_result_file(result_file: Path | None, lines: list[str]) -> None:
    if result_file is None:
        for line in lines:
            click.echo(line)
        return
    with result_file.open("a", encoding="utf-8") as out:
        out.write("".join(f"{line}\n" for line in lines))


def write_summary_file(summary_file: Path | None, text: str) -> None:
    if summary_file is None:
        click.echo(text, nl=False)
        return
    with summary_file.open("a", encoding="utf-8") as summary:
        summary.write(text)


PROFILES_HELP = "Derive the per-tenant traffic of the physical tenants load test."

PROFILES_EPILOG = """\b
Output:
  The step outputs `physical-tenant-count`, `profiles` and `default-tenant-flags`, plus a Markdown
  table with the role, weight, rate, offered load and workers of every tenant. They are appended to
  --result-file and --summary-file, which default to $GITHUB_OUTPUT and $GITHUB_STEP_SUMMARY, so the
  workflow needs no extra wiring. Without them, both are printed to stdout.

\b
Examples:
  # The prepare job of the physical tenants workflow:
  loadtestctl physical-tenants profiles

\b
  # Noisy neighbour next to quiet tenants, previewed locally:
  loadtestctl physical-tenants profiles --tenant-count 10 --saturating-tenant-count 1 \\
    --saturating-multiplier 3 --quiet-multiplier 0.85

\b
  # Reference run without a noisy neighbour, at a fixed total load:
  loadtestctl physical-tenants profiles --saturating-tenant-count 0 --total-rate 300
"""


@click.command("profiles", help=PROFILES_HELP, epilog=PROFILES_EPILOG)
@option(
    "--tenant-count",
    envvar="TENANT_COUNT",
    type=click.IntRange(min=1),
    default=10,
    show_default=True,
    help="Total number of tenants including the default tenant; the others are pt1..ptN. 1 runs the default "
    "tenant only.",
)
@option(
    "--saturating-tenant-count",
    envvar="SATURATING_COUNT",
    type=int,
    default=1,
    show_default=True,
    help="How many tenants offer more than the cluster can process (pt1..ptS). 0 is the reference run without noise.",
)
@option(
    "--saturating-multiplier",
    envvar="SATURATING_MULTIPLIER",
    type=float,
    default=3.0,
    show_default=True,
    help="Load of each saturating tenant as a multiple of its allowance (2-5 in the user stories).",
)
@option(
    "--quiet-multiplier",
    envvar="QUIET_MULTIPLIER",
    type=float,
    default=0.85,
    show_default=True,
    help="Load of each quiet tenant, including the default tenant, as a multiple of its allowance.",
)
@option(
    "--worker-replicas-per-100-pi",
    envvar="WORKER_REPLICAS_PER_100_PI",
    type=float,
    default=0.4,
    show_default=True,
    help="Worker replicas per 100 PI/s of a tenant, scaled linearly and rounded up, at least one.",
)
@option(
    "--tenant-weights",
    envvar="TENANT_WEIGHTS",
    default="",
    help="Relative share of tenants, e.g. 'pt2=3,default=2'. Unlisted tenants have weight 1.",
)
@option(
    "--tenant-overrides",
    envvar="TENANT_OVERRIDES",
    default="",
    help="Fixed load of single tenants as a multiple of their allowance, e.g. 'pt3=4,pt5=0.5,default=0.1'. "
    "Never rescaled.",
)
@option(
    "--total-rate",
    envvar="TOTAL_RATE",
    type=float,
    default=0.0,
    show_default=True,
    help="Keep the total load at this many PI/s by scaling the quiet tenants. 0 disables.",
)
@option(
    "--secondary-storage-type",
    envvar="STORAGE",
    default="elasticsearch",
    show_default=True,
    help="Secondary storage shared by all tenants.",
)
@option(
    "--cluster-capacity-rate",
    envvar="CAPACITY_RATE",
    default="",
    help="Process instances/s the cluster sustains. Empty uses the uncalibrated estimate for Elasticsearch, "
    "OpenSearch and PostgreSQL; other storages need a calibrated value.",
)
@option(
    "--prefer-rest/--no-prefer-rest",
    envvar="PREFER_REST",
    default=True,
    show_default=True,
    help="REST (what customers use) or gRPC (isolates the engine from gateway overhead) load testers. The "
    "capacity differs per API.",
)
@option(
    "--result-file",
    envvar="GITHUB_OUTPUT",
    type=click.Path(dir_okay=False, path_type=Path),
    help="File to append the step outputs to, usually $GITHUB_OUTPUT. Prints them to stdout if not given.",
)
@option(
    "--summary-file",
    envvar="GITHUB_STEP_SUMMARY",
    type=click.Path(dir_okay=False, path_type=Path),
    help="File to append the Markdown summary to, usually $GITHUB_STEP_SUMMARY. Prints it to stdout if not given.",
)
def profiles(
    tenant_count: int,
    saturating_tenant_count: int,
    saturating_multiplier: float,
    quiet_multiplier: float,
    worker_replicas_per_100_pi: float,
    tenant_weights: str,
    tenant_overrides: str,
    total_rate: float,
    secondary_storage_type: str,
    cluster_capacity_rate: str,
    prefer_rest: bool,
    result_file: Path | None,
    summary_file: Path | None,
) -> None:
    try:
        physical_tenants = tenant_count - 1
        capacity = capacity_of(secondary_storage_type, cluster_capacity_rate, prefer_rest)
        tenants = compute(
            tenant_count=physical_tenants,
            saturating_count=saturating_tenant_count,
            capacity=capacity,
            saturating_multiplier=saturating_multiplier,
            quiet_multiplier=quiet_multiplier,
            weights=tenant_weights,
            overrides=tenant_overrides,
            total_rate=total_rate,
        )
    except (InputError, ValueError) as error:
        # Nothing is written, so a failed prepare job cannot deploy a stale or partial profile.
        click.echo(f"::error::{error}", err=True)
        raise click.exceptions.Exit(1) from error

    tenant_profiles, default_flags, _, table = render(tenants, capacity, worker_replicas_per_100_pi)
    write_result_file(result_file, result_lines(physical_tenants, tenant_profiles, default_flags))
    write_summary_file(summary_file, summary_text(capacity, cluster_capacity_rate, prefer_rest, table))
